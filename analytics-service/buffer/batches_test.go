package buffer

import (
	"context"
	"testing"
	"time"

	"github.com/alicebob/miniredis/v2"
	"github.com/redis/go-redis/v9"
)

func newRedis(t *testing.T) (*miniredis.Miniredis, *redis.Client) {
	t.Helper()
	mr := miniredis.RunT(t)
	rdb := redis.NewClient(&redis.Options{Addr: mr.Addr()})
	t.Cleanup(func() { _ = rdb.Close() })
	return mr, rdb
}

func TestSealEmptyCreatesNoBatch(t *testing.T) {
	_, rdb := newRedis(t)
	b := NewBatches(rdb)
	_, ok, err := b.Seal(context.Background())
	if err != nil || ok {
		t.Fatalf("Seal on empty = ok %v err %v", ok, err)
	}
	ids, _ := b.Pending(context.Background())
	if len(ids) != 0 {
		t.Fatalf("pending = %v", ids)
	}
}

func appendView(t *testing.T, rdb *redis.Client, event string) {
	t.Helper()
	if err := NewViews(rdb).Append(View{EventID: event, ViewedAt: time.Unix(0, 0)}); err != nil {
		t.Fatal(err)
	}
}

func TestSealLoadAck(t *testing.T) {
	ctx := context.Background()
	mr, rdb := newRedis(t)
	b := NewBatches(rdb)

	appendView(t, rdb, "1")
	appendView(t, rdb, "2")
	_, _ = mr.RPush(liveViewsKey, "not json")
	id, ok, err := b.Seal(ctx)
	if err != nil || !ok {
		t.Fatalf("seal: %v %v", ok, err)
	}
	appendView(t, rdb, "3") // waits for the next batch

	for range 2 { // loading does not change a batch
		batch, err := b.Load(ctx, id)
		if err != nil || len(batch.Views) != 2 || batch.Views[1].EventID != "2" || batch.Malformed != 1 {
			t.Fatalf("batch = %+v err %v", batch, err)
		}
	}
	id2, ok, err := b.Seal(ctx)
	if err != nil || !ok {
		t.Fatalf("second seal: %v %v", ok, err)
	}
	if batch, _ := b.Load(ctx, id2); len(batch.Views) != 1 || batch.Views[0].EventID != "3" {
		t.Fatalf("second batch = %+v", batch)
	}
	if ids, _ := b.Pending(ctx); len(ids) != 2 || ids[0] != id || ids[1] != id2 {
		t.Fatalf("pending = %v, want [%s %s]", ids, id, id2)
	}

	for range 2 { // idempotent
		if err := b.Ack(ctx, id); err != nil {
			t.Fatal(err)
		}
	}
	if ids, _ := b.Pending(ctx); len(ids) != 1 || ids[0] != id2 {
		t.Fatalf("pending after ack = %v", ids)
	}
	if mr.Exists(batchViewsKey(id)) {
		t.Fatal("an acked batch must be deleted")
	}
}

// The consumer gives the message back to the broker when it cannot be stored.
func TestAppendReportsAnUnavailableRedis(t *testing.T) {
	mr, rdb := newRedis(t)
	mr.SetError("LOADING")
	if err := NewViews(rdb).Append(View{EventID: "1"}); err == nil {
		t.Fatal("expected an error")
	}
}

func TestPendingSinceReportsOldestBatch(t *testing.T) {
	_, rdb := newRedis(t)
	b := NewBatches(rdb)
	if n, _, err := b.PendingSince(context.Background()); n != 0 || err != nil {
		t.Fatalf("n=%d err=%v", n, err)
	}
	sealedAt := time.Date(2026, 12, 17, 10, 0, 0, 0, time.UTC)
	b.now = func() time.Time { return sealedAt }
	for range 2 {
		appendView(t, rdb, "1")
		if _, _, err := b.Seal(context.Background()); err != nil {
			t.Fatal(err)
		}
	}
	if n, oldest, err := b.PendingSince(context.Background()); n != 2 || !oldest.Equal(sealedAt) || err != nil {
		t.Fatalf("n=%d oldest=%v err=%v", n, oldest, err)
	}
}
