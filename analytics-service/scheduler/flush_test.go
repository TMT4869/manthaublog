package scheduler

import (
	"analytics-service/buffer"
	"analytics-service/db"
	"analytics-service/publisher"
	"context"
	"errors"
	"sync"
	"testing"
	"time"

	"github.com/alicebob/miniredis/v2"
	"github.com/redis/go-redis/v9"
	"go.uber.org/zap"
)

const (
	postA = "11111111-1111-1111-1111-111111111111"
	postB = "22222222-2222-2222-2222-222222222222"
	day   = "2026-12-04"
)

// fakeStore mimics db.Analytics.ApplyBatch semantics: all-or-nothing, and a
// batch ID is applied at most once.
type fakeStore struct {
	mu      sync.Mutex
	applied map[string]bool
	stats   map[string]int64 // postID|date -> views
	details []db.ViewDetail
	skips   int

	failBefore error                // returned before any change (crash/error before commit)
	failAfter  error                // returned after commit (commit ack lost)
	onApply    func()               // runs inside ApplyBatch, before commit
	calls      func(batchID string) // observes every call
	failTotal  error                // returned by GetTotalViews
}

func newFakeStore() *fakeStore {
	return &fakeStore{applied: map[string]bool{}, stats: map[string]int64{}}
}

func (f *fakeStore) ApplyBatch(_ context.Context, id string, rows []db.StatRow, details []db.ViewDetail) (bool, error) {
	if f.onApply != nil {
		f.onApply()
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.calls != nil {
		f.calls(id)
	}
	if f.failBefore != nil {
		return false, f.failBefore
	}
	if f.applied[id] {
		f.skips++
		return false, nil
	}
	f.applied[id] = true
	for _, r := range rows {
		f.stats[r.PostID+"|"+r.Date] += r.Views
	}
	f.details = append(f.details, details...)
	if f.failAfter != nil {
		return false, f.failAfter
	}
	return true, nil
}

func (f *fakeStore) GetTotalViews(_ context.Context, postID string) (int64, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.failTotal != nil {
		return 0, f.failTotal
	}
	var total int64
	for k, v := range f.stats {
		if len(k) > len(postID) && k[:len(postID)] == postID {
			total += v
		}
	}
	return total, nil
}

func (f *fakeStore) views(postID string) int64 {
	n, _ := f.GetTotalViews(context.Background(), postID)
	return n
}

func (f *fakeStore) detailCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.details)
}

type fakePub struct {
	mu     sync.Mutex
	events []publisher.ViewCountUpdatedEvent
	fail   func(postID string) error
}

func (p *fakePub) PublishViewCountUpdated(_ context.Context, e publisher.ViewCountUpdatedEvent) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.fail != nil {
		if err := p.fail(e.PostID); err != nil {
			return err
		}
	}
	p.events = append(p.events, e)
	return nil
}

func (p *fakePub) last(postID string) (int64, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for i := len(p.events) - 1; i >= 0; i-- {
		if p.events[i].PostID == postID {
			return p.events[i].ViewCount, true
		}
	}
	return 0, false
}

type env struct {
	mr      *miniredis.Miniredis
	rdb     *redis.Client
	views   *buffer.ViewBuffer
	details *buffer.DetailBuffer
	batches *buffer.Batches
	store   *fakeStore
	pub     *fakePub
}

func newEnv(t *testing.T) *env {
	t.Helper()
	mr := miniredis.RunT(t)
	rdb := redis.NewClient(&redis.Options{Addr: mr.Addr()})
	t.Cleanup(func() { _ = rdb.Close() })
	return &env{
		mr: mr, rdb: rdb,
		views:   buffer.NewViewBuffer(rdb),
		details: buffer.NewDetailBuffer(rdb),
		batches: buffer.NewBatches(rdb),
		store:   newFakeStore(),
		pub:     &fakePub{},
	}
}

// newScheduler simulates a (re)started process sharing Redis and the DB.
func (e *env) newScheduler() *Scheduler {
	return New(buffer.NewBatches(e.rdb), buffer.NewDetailBuffer(e.rdb), e.store, e.pub, zap.NewNop())
}

func (e *env) track(t *testing.T, postID string, n int) {
	t.Helper()
	for i := 0; i < n; i++ {
		if err := e.views.Track(postID, day); err != nil {
			t.Fatal(err)
		}
		e.details.Append(buffer.ViewDetail{PostID: postID, ViewedAt: time.Now()})
	}
}

func (e *env) pending(t *testing.T) []string {
	t.Helper()
	ids, err := e.batches.Pending(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	return ids
}

func TestCrashBeforeCommitIsRetried(t *testing.T) {
	e := newEnv(t)
	e.track(t, postA, 3)
	e.track(t, postB, 2)

	e.store.failBefore = errors.New("db down")
	if err := e.newScheduler().Tick(context.Background()); err == nil {
		t.Fatal("expected tick error")
	}
	if got := len(e.pending(t)); got != 1 {
		t.Fatalf("pending batches = %d, want 1", got)
	}
	if e.store.views(postA) != 0 || e.store.detailCount() != 0 {
		t.Fatal("nothing must be applied before commit")
	}

	// Restart with DB back.
	e.store.failBefore = nil
	if err := e.newScheduler().Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := e.store.views(postA); got != 3 {
		t.Fatalf("postA views = %d, want 3", got)
	}
	if got := e.store.views(postB); got != 2 {
		t.Fatalf("postB views = %d, want 2", got)
	}
	if got := e.store.detailCount(); got != 5 {
		t.Fatalf("details = %d, want 5", got)
	}
	if got := len(e.pending(t)); got != 0 {
		t.Fatalf("pending batches = %d, want 0", got)
	}
	if v, ok := e.pub.last(postA); !ok || v != 3 {
		t.Fatalf("published postA = %d,%v want 3", v, ok)
	}
	if keys := e.mr.Keys(); len(keys) != 0 {
		t.Fatalf("redis should be empty after ack, got %v", keys)
	}
}

func TestCrashAfterCommitBeforeCleanup(t *testing.T) {
	e := newEnv(t)
	e.track(t, postA, 4)

	s := e.newScheduler()
	s.afterCommit = func(string) { panic("process killed after commit") }
	func() {
		defer func() {
			if recover() == nil {
				t.Fatal("expected simulated crash")
			}
		}()
		_ = s.Tick(context.Background())
	}()
	if got := e.store.views(postA); got != 4 {
		t.Fatalf("committed views = %d, want 4", got)
	}
	if got := len(e.pending(t)); got != 1 {
		t.Fatalf("batch must still be pending after crash, got %d", got)
	}

	// Restart: the batch is recognised as applied and only cleaned up.
	if err := e.newScheduler().Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := e.store.views(postA); got != 4 {
		t.Fatalf("views after restart = %d, want 4 (no double count)", got)
	}
	if got := e.store.detailCount(); got != 4 {
		t.Fatalf("details = %d, want 4", got)
	}
	if e.store.skips != 1 {
		t.Fatalf("skips = %d, want 1", e.store.skips)
	}
	if got := len(e.pending(t)); got != 0 {
		t.Fatalf("pending = %d, want 0", got)
	}
	if v, ok := e.pub.last(postA); !ok || v != 4 {
		t.Fatalf("republished postA = %d,%v want 4", v, ok)
	}
}

func TestCommitAckLostIsNotDoubleCounted(t *testing.T) {
	e := newEnv(t)
	e.track(t, postA, 2)

	e.store.failAfter = errors.New("connection reset during COMMIT")
	if err := e.newScheduler().Tick(context.Background()); err == nil {
		t.Fatal("expected error")
	}
	e.store.failAfter = nil
	if err := e.newScheduler().Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := e.store.views(postA); got != 2 {
		t.Fatalf("views = %d, want 2", got)
	}
	if got := len(e.pending(t)); got != 0 {
		t.Fatalf("pending = %d, want 0", got)
	}
}

func TestViewsArrivingDuringFlushCountedOnce(t *testing.T) {
	e := newEnv(t)
	e.track(t, postA, 5)

	arrived := false
	e.store.onApply = func() {
		if arrived {
			return
		}
		arrived = true
		// Views arriving after Seal, while the batch is being written.
		e.track(t, postA, 3)
		e.track(t, postB, 1)
	}
	s := e.newScheduler()
	if err := s.Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := e.store.views(postA); got != 5 {
		t.Fatalf("after first flush postA = %d, want 5", got)
	}
	if err := s.Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := e.store.views(postA); got != 8 {
		t.Fatalf("postA = %d, want 8", got)
	}
	if got := e.store.views(postB); got != 1 {
		t.Fatalf("postB = %d, want 1", got)
	}
	if got := e.store.detailCount(); got != 9 {
		t.Fatalf("details = %d, want 9", got)
	}
}

func TestConcurrentTrackingWithFailingFlushes(t *testing.T) {
	e := newEnv(t)
	s := e.newScheduler()

	var calls int
	e.store.calls = func(string) {
		calls++
		// Every third DB call fails before commit.
		if calls%3 == 0 {
			e.store.failBefore = errors.New("transient")
		} else {
			e.store.failBefore = nil
		}
	}

	const workers, perWorker = 8, 300
	var wg sync.WaitGroup
	for w := 0; w < workers; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < perWorker; i++ {
				if err := e.views.Track(postA, day); err != nil {
					t.Error(err)
					return
				}
			}
		}()
	}
	done := make(chan struct{})
	go func() { wg.Wait(); close(done) }()
loop:
	for {
		select {
		case <-done:
			break loop
		default:
			_ = s.Tick(context.Background())
		}
	}
	// Drain the rest (retry until no pending batches remain).
	e.store.calls = nil
	e.store.mu.Lock()
	e.store.failBefore = nil
	e.store.mu.Unlock()
	if err := s.Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := e.store.views(postA); got != workers*perWorker {
		t.Fatalf("views = %d, want %d", got, workers*perWorker)
	}
	if got := len(e.pending(t)); got != 0 {
		t.Fatalf("pending = %d, want 0", got)
	}
}

func TestLegacyKeysAreMigrated(t *testing.T) {
	e := newEnv(t)
	if err := e.mr.Set("analytics:views:"+postA+":"+day, "7"); err != nil {
		t.Fatal(err)
	}
	e.track(t, postA, 1)
	if err := e.newScheduler().Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := e.store.views(postA); got != 8 {
		t.Fatalf("views = %d, want 8", got)
	}
	if e.mr.Exists("analytics:views:" + postA + ":" + day) {
		t.Fatal("legacy key should be removed")
	}
}

func TestDetailsHeldWhileRedisDownAreFlushedLater(t *testing.T) {
	e := newEnv(t)
	s := New(e.batches, e.details, e.store, e.pub, zap.NewNop())

	e.mr.SetError("LOADING redis is down")
	e.details.Append(buffer.ViewDetail{PostID: postA, ViewedAt: time.Now()})
	if got := e.details.Held(); got != 1 {
		t.Fatalf("held = %d, want 1", got)
	}
	if err := s.Tick(context.Background()); err == nil {
		t.Fatal("expected error while redis is down")
	}
	e.mr.SetError("")
	if err := s.Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := e.details.Held(); got != 0 {
		t.Fatalf("held = %d, want 0", got)
	}
	if got := e.store.detailCount(); got != 1 {
		t.Fatalf("details = %d, want 1", got)
	}
}

func TestInvalidEntriesDoNotPoisonBatch(t *testing.T) {
	e := newEnv(t)
	e.track(t, postA, 1)
	if err := e.views.Track("not-a-uuid", day); err != nil {
		t.Fatal(err)
	}
	if err := e.views.Track(postB, "bad-date"); err != nil {
		t.Fatal(err)
	}
	bad := "x"
	e.details.Append(buffer.ViewDetail{PostID: postB, ViewerID: &bad, ViewedAt: time.Now()})

	if err := e.newScheduler().Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got := e.store.views(postA); got != 1 {
		t.Fatalf("postA = %d, want 1", got)
	}
	if got := e.store.detailCount(); got != 2 {
		t.Fatalf("details = %d, want 2", got)
	}
	if e.store.details[1].ViewerID != nil {
		t.Fatal("invalid viewer id should be cleared")
	}
	if got := len(e.pending(t)); got != 0 {
		t.Fatalf("pending = %d, want 0", got)
	}
}

// DB committed, then the broker refuses one of two totals: the batch must stay pending, and the
// retry (after a restart) resends every total without counting the views twice.
func TestBatchStaysPendingUntilEveryTotalIsPublished(t *testing.T) {
	e := newEnv(t)
	e.track(t, postA, 3)
	e.track(t, postB, 2)
	e.pub.fail = func(postID string) error {
		if postID == postB {
			return errors.New("broker nack")
		}
		return nil
	}

	for i := 0; i < 2; i++ {
		if err := e.newScheduler().Tick(context.Background()); err == nil {
			t.Fatal("expected error")
		}
		if got := len(e.pending(t)); got != 1 {
			t.Fatalf("pending = %d, want 1", got)
		}
	}

	// More views arrive while the broker is down; the old batch must publish the newest total.
	e.track(t, postB, 4)
	e.pub.fail = nil
	if err := e.newScheduler().Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if a, b := e.store.views(postA), e.store.views(postB); a != 3 || b != 6 {
		t.Fatalf("views = %d/%d, want 3/6", a, b)
	}
	va, _ := e.pub.last(postA)
	vb, _ := e.pub.last(postB)
	if va != 3 || vb != 6 || len(e.pending(t)) != 0 {
		t.Fatalf("published %d/%d pending %d", va, vb, len(e.pending(t)))
	}
}

func TestBatchStaysPendingWhenTotalCannotBeRead(t *testing.T) {
	e := newEnv(t)
	e.track(t, postA, 1)
	e.store.failTotal = errors.New("db down")
	if err := e.newScheduler().Tick(context.Background()); err == nil || len(e.pending(t)) != 1 {
		t.Fatalf("err=%v pending=%d", err, len(e.pending(t)))
	}
	e.store.failTotal = nil
	if err := e.newScheduler().Tick(context.Background()); err != nil {
		t.Fatal(err)
	}
	if v, ok := e.pub.last(postA); !ok || v != 1 || e.store.views(postA) != 1 {
		t.Fatalf("published %d,%v", v, ok)
	}
}
