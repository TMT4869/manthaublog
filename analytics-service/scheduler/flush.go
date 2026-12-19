package scheduler

import (
	"analytics-service/buffer"
	"analytics-service/db"
	"analytics-service/publisher"
	"context"
	"errors"
	"fmt"
	"regexp"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/robfig/cron/v3"
	"go.uber.org/zap"
)

// Store is the DB side of a flush. *db.Analytics implements it.
type Store interface {
	ApplyBatch(ctx context.Context, batchID string, rows []db.StatRow, details []db.ViewDetail) (applied bool, err error)
	GetTotalViews(ctx context.Context, postID string) (int64, error)
}

// Publisher is implemented by *publisher.Publisher.
type Publisher interface {
	PublishViewCountUpdated(ctx context.Context, event publisher.ViewCountUpdatedEvent) error
}

// Scheduler flushes buffered analytics from Redis to PostgreSQL every minute.
//
// Each tick:
//  1. migrate legacy counter keys into the live hash (rolling-deploy safety);
//  2. re-push details held in memory while Redis was down;
//  3. Seal: atomically move live counters+details into a batch with a stable ID
//     and add it to the pending set;
//  4. for every pending batch (oldest first, including leftovers from a crash):
//     ApplyBatch in one DB transaction that also records the batch ID
//     (skipped if already applied) -> publish totals read from the DB ->
//     Ack (delete batch keys, remove from pending) once the broker confirmed every total.
//
// A crash before commit leaves the batch pending and it is applied on the next
// tick; after commit the batch is recognised via applied_batches, so a crash or a
// failed publish only repeats the publishing. Totals are absolute, so that is harmless.
type Scheduler struct {
	batches   *buffer.Batches
	detailBuf *buffer.DetailBuffer
	store     Store
	pub       Publisher
	logger    *zap.Logger

	mu   sync.Mutex
	cron *cron.Cron

	// afterCommit is a test hook invoked right after ApplyBatch succeeds.
	afterCommit func(batchID string)
}

func New(batches *buffer.Batches, detailBuf *buffer.DetailBuffer, store Store, pub Publisher, logger *zap.Logger) *Scheduler {
	return &Scheduler{batches: batches, detailBuf: detailBuf, store: store, pub: pub, logger: logger}
}

// Start recovers pending batches immediately, then flushes every minute.
func (s *Scheduler) Start() {
	s.cron = cron.New(cron.WithChain(cron.SkipIfStillRunning(cron.DiscardLogger)))
	s.cron.AddFunc("@every 1m", func() { _ = s.Tick(context.Background()) })
	s.cron.Start()
	go func() { _ = s.Tick(context.Background()) }()
}

// Stop waits for a running tick, then runs a final flush so nothing stays in
// memory (fallback details) or Redis longer than necessary.
func (s *Scheduler) Stop(ctx context.Context) {
	if s.cron != nil {
		select {
		case <-s.cron.Stop().Done():
		case <-ctx.Done():
		}
	}
	_ = s.Tick(ctx)
	if held := s.detailBuf.Held(); held > 0 {
		s.logger.Error("view details still held in memory at shutdown (Redis unavailable); they will be lost", zap.Int("details", held))
	}
}

// Tick runs one flush cycle. Safe to call concurrently (calls are serialized).
func (s *Scheduler) Tick(ctx context.Context) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	var errs []error

	if n, err := s.batches.MigrateLegacy(ctx); err != nil {
		s.logger.Error("migrate legacy view keys failed", zap.Error(err))
		errs = append(errs, err)
	} else if n > 0 {
		s.logger.Info("migrated legacy view keys", zap.Int("keys", n))
	}

	if n, err := s.detailBuf.Spill(ctx); err != nil {
		s.logger.Error("spill in-memory view details to redis failed", zap.Int("held", s.detailBuf.Held()), zap.Error(err))
		errs = append(errs, err)
	} else if n > 0 {
		s.logger.Info("spilled in-memory view details to redis", zap.Int("details", n))
	}
	if dropped := s.detailBuf.Dropped(); dropped > 0 {
		s.logger.Warn("view details dropped since start", zap.Int64("dropped", dropped))
	}

	if _, _, err := s.batches.Seal(ctx); err != nil {
		// Still process batches sealed earlier.
		s.logger.Error("seal analytics batch failed", zap.Error(err))
		errs = append(errs, err)
	}

	ids, err := s.batches.Pending(ctx)
	if err != nil {
		s.logger.Error("list pending analytics batches failed", zap.Error(err))
		return errors.Join(append(errs, err)...)
	}
	for _, id := range ids {
		if err := s.processBatch(ctx, id); err != nil {
			s.logger.Error("flush analytics batch failed, will retry", zap.String("batch_id", id), zap.Error(err))
			errs = append(errs, err)
		}
	}
	return errors.Join(errs...)
}

func (s *Scheduler) processBatch(ctx context.Context, id string) error {
	batch, err := s.batches.Load(ctx, id)
	if err != nil {
		return err
	}
	if batch.Malformed > 0 {
		s.logger.Warn("skipping malformed entries in batch", zap.String("batch_id", id), zap.Int("entries", batch.Malformed))
	}

	rows, details, postIDs := s.toStoreRows(batch)

	applied := false
	if len(rows) > 0 || len(details) > 0 {
		applied, err = s.store.ApplyBatch(ctx, id, rows, details)
		if err != nil {
			return err
		}
	}
	if s.afterCommit != nil {
		s.afterCommit(id)
	}

	// Not acked on failure: ApplyBatch skips the batch next time and only the totals are resent.
	if err := s.publishTotals(ctx, postIDs); err != nil {
		return err
	}

	if err := s.batches.Ack(ctx, id); err != nil {
		return err
	}
	s.logger.Info("analytics batch flushed",
		zap.String("batch_id", id),
		zap.Bool("already_applied", !applied && (len(rows) > 0 || len(details) > 0)),
		zap.Int("stat_rows", len(rows)),
		zap.Int("details", len(details)),
		zap.Int("posts", len(postIDs)),
	)
	return nil
}

var uuidRe = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

// toStoreRows converts a batch into DB rows, dropping or repairing values that
// PostgreSQL would reject. A batch is retried until it commits, so one bad value
// must not make the whole batch permanently unappliable.
func (s *Scheduler) toStoreRows(b *buffer.Batch) ([]db.StatRow, []db.ViewDetail, []string) {
	rows := make([]db.StatRow, 0, len(b.Counts))
	seen := make(map[string]struct{})
	var postIDs []string
	invalid := 0
	for _, c := range b.Counts {
		if !uuidRe.MatchString(c.PostID) {
			invalid++
			continue
		}
		if _, err := time.Parse("2006-01-02", c.Date); err != nil {
			invalid++
			continue
		}
		rows = append(rows, db.StatRow{PostID: c.PostID, Date: c.Date, Views: c.Views})
		if _, ok := seen[c.PostID]; !ok {
			seen[c.PostID] = struct{}{}
			postIDs = append(postIDs, c.PostID)
		}
	}

	details := make([]db.ViewDetail, 0, len(b.Details))
	for _, d := range b.Details {
		if !uuidRe.MatchString(d.PostID) {
			invalid++
			continue
		}
		viewer := d.ViewerID
		if viewer != nil && !uuidRe.MatchString(*viewer) {
			viewer = nil
		}
		details = append(details, db.ViewDetail{
			PostID:          d.PostID,
			ViewerID:        viewer,
			IPHash:          truncate(d.IPHash, 64),
			ReadTimeSeconds: d.ReadTimeSeconds,
			Referrer:        truncate(d.Referrer, 255),
			ViewedAt:        d.ViewedAt,
		})
	}
	if invalid > 0 {
		s.logger.Warn("dropping invalid analytics entries", zap.String("batch_id", b.ID), zap.Int("entries", invalid))
	}
	return rows, details, postIDs
}

func truncate(s *string, maxRunes int) *string {
	if s == nil || utf8.RuneCountInString(*s) <= maxRunes {
		return s
	}
	r := []rune(*s)
	out := string(r[:maxRunes])
	return &out
}

// publishTotals publishes absolute totals read from the DB after commit, so publishing them again
// is harmless. The first failure stops the loop: the batch stays pending and the next tick reads
// and publishes every total again, newer ones included.
func (s *Scheduler) publishTotals(ctx context.Context, postIDs []string) error {
	for _, postID := range postIDs {
		total, err := s.store.GetTotalViews(ctx, postID)
		if err != nil {
			return fmt.Errorf("total views of %s: %w", postID, err)
		}
		if err := s.pub.PublishViewCountUpdated(ctx, publisher.ViewCountUpdatedEvent{
			PostID:    postID,
			ViewCount: total,
		}); err != nil {
			return fmt.Errorf("publish total views of %s: %w", postID, err)
		}
	}
	return nil
}
