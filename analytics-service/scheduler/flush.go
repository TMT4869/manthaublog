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
	"unicode/utf8"

	"github.com/robfig/cron/v3"
	"go.uber.org/zap"
)

// Store is the DB side of a flush. *db.Analytics implements it.
type Store interface {
	SaveViews(ctx context.Context, views []db.View) (counted int64, err error)
	GetTotalViews(ctx context.Context, postID string) (int64, error)
}

// Publisher is implemented by *publisher.Publisher.
type Publisher interface {
	PublishViewCountUpdated(ctx context.Context, event publisher.ViewCountUpdatedEvent) error
}

// Scheduler flushes buffered views from Redis to PostgreSQL every minute.
//
// Each tick:
//  1. Seal: atomically move the live views into a batch and add it to the pending set;
//  2. for every pending batch (oldest first, including leftovers from a crash):
//     SaveViews -> publish totals read from the DB -> Ack (delete the batch, remove from pending)
//     once the broker confirmed every total.
//
// After a crash or a failure at any point the batch is still pending and goes through step 2 again.
// That is harmless: the database counts an event ID once, and the published totals are absolute.
type Scheduler struct {
	batches *buffer.Batches
	store   Store
	pub     Publisher
	logger  *zap.Logger

	mu   sync.Mutex
	cron *cron.Cron

	// afterCommit is a test hook invoked right after SaveViews succeeds.
	afterCommit func(batchID string)
}

func New(batches *buffer.Batches, store Store, pub Publisher, logger *zap.Logger) *Scheduler {
	return &Scheduler{batches: batches, store: store, pub: pub, logger: logger}
}

// Start recovers pending batches immediately, then flushes every minute.
func (s *Scheduler) Start() {
	s.cron = cron.New(cron.WithChain(cron.SkipIfStillRunning(cron.DiscardLogger)))
	s.cron.AddFunc("@every 1m", func() { _ = s.Tick(context.Background()) })
	s.cron.Start()
	go func() { _ = s.Tick(context.Background()) }()
}

// Stop waits for a running tick, then runs a final flush.
func (s *Scheduler) Stop(ctx context.Context) {
	if s.cron != nil {
		select {
		case <-s.cron.Stop().Done():
		case <-ctx.Done():
		}
	}
	_ = s.Tick(ctx)
}

// Tick runs one flush cycle. Safe to call concurrently (calls are serialized).
func (s *Scheduler) Tick(ctx context.Context) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	var errs []error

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

	views, postIDs := s.toStoreViews(batch)
	var counted int64
	if len(views) > 0 {
		if counted, err = s.store.SaveViews(ctx, views); err != nil {
			return err
		}
	}
	if s.afterCommit != nil {
		s.afterCommit(id)
	}

	// Not acked on failure: next time no view is counted again and only the totals are resent.
	if err := s.publishTotals(ctx, postIDs); err != nil {
		return err
	}

	if err := s.batches.Ack(ctx, id); err != nil {
		return err
	}
	s.logger.Info("analytics batch flushed",
		zap.String("batch_id", id),
		zap.Int("views", len(views)),
		zap.Int64("counted", counted),
		zap.Int("posts", len(postIDs)),
	)
	return nil
}

var uuidRe = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

// toStoreViews drops or repairs values that PostgreSQL would reject. A batch is retried until it
// commits, so one bad value must not make the whole batch permanently unappliable.
func (s *Scheduler) toStoreViews(b *buffer.Batch) (views []db.View, postIDs []string) {
	seen := make(map[string]struct{})
	invalid := 0
	for _, v := range b.Views {
		if !uuidRe.MatchString(v.EventID) || !uuidRe.MatchString(v.PostID) || !uuidRe.MatchString(v.AuthorID) {
			invalid++
			continue
		}
		viewer := v.ViewerID
		if viewer != nil && !uuidRe.MatchString(*viewer) {
			viewer = nil
		}
		views = append(views, db.View{
			EventID:  v.EventID,
			PostID:   v.PostID,
			AuthorID: v.AuthorID,
			ViewerID: viewer,
			IPHash:   truncate(v.IPHash, 64),
			Referrer: truncate(v.Referrer, 255),
			ViewedAt: v.ViewedAt,
		})
		if _, ok := seen[v.PostID]; !ok {
			seen[v.PostID] = struct{}{}
			postIDs = append(postIDs, v.PostID)
		}
	}
	if invalid > 0 {
		s.logger.Warn("dropping invalid analytics entries", zap.String("batch_id", b.ID), zap.Int("entries", invalid))
	}
	return views, postIDs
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
