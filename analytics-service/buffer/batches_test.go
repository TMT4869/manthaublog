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

func TestSealMovesLiveKeysAndNewViewsGoToFreshKeys(t *testing.T) {
	ctx := context.Background()
	_, rdb := newRedis(t)
	vb, db, b := NewViewBuffer(rdb), NewDetailBuffer(rdb), NewBatches(rdb)
	ref := "https://example.com"

	_ = vb.Track("p1", "2026-12-04")
	_ = vb.Track("p1", "2026-12-04")
	db.Append(ViewDetail{PostID: "p1", Referrer: &ref, ReadTimeSeconds: 3, ViewedAt: time.Unix(100, 0).UTC()})

	id, ok, err := b.Seal(ctx)
	if err != nil || !ok {
		t.Fatalf("seal: %v %v", ok, err)
	}
	_ = vb.Track("p1", "2026-12-04") // arrives after seal

	batch, err := b.Load(ctx, id)
	if err != nil {
		t.Fatal(err)
	}
	if len(batch.Counts) != 1 || batch.Counts[0].Views != 2 {
		t.Fatalf("counts = %+v", batch.Counts)
	}
	if len(batch.Details) != 1 || *batch.Details[0].Referrer != ref || batch.Details[0].ReadTimeSeconds != 3 ||
		!batch.Details[0].ViewedAt.Equal(time.Unix(100, 0)) {
		t.Fatalf("details = %+v", batch.Details)
	}

	id2, ok, err := b.Seal(ctx)
	if err != nil || !ok || id2 == id {
		t.Fatalf("second seal: %s %v %v", id2, ok, err)
	}
	batch2, _ := b.Load(ctx, id2)
	if len(batch2.Counts) != 1 || batch2.Counts[0].Views != 1 {
		t.Fatalf("second batch counts = %+v", batch2.Counts)
	}

	ids, _ := b.Pending(ctx)
	if len(ids) != 2 || ids[0] != id || ids[1] != id2 {
		t.Fatalf("pending = %v, want [%s %s]", ids, id, id2)
	}

	if err := b.Ack(ctx, id); err != nil {
		t.Fatal(err)
	}
	if err := b.Ack(ctx, id); err != nil { // idempotent
		t.Fatal(err)
	}
	ids, _ = b.Pending(ctx)
	if len(ids) != 1 || ids[0] != id2 {
		t.Fatalf("pending after ack = %v", ids)
	}
	if n, _ := rdb.Exists(ctx, batchViewsKey(id), batchDetailsKey(id)).Result(); n != 0 {
		t.Fatal("acked batch keys must be deleted")
	}
}

func TestMigrateLegacySkipsNonNumeric(t *testing.T) {
	ctx := context.Background()
	mr, rdb := newRedis(t)
	_ = mr.Set("analytics:views:p1:2026-12-04", "3")
	_ = mr.Set("analytics:views:p2:2026-12-04", "garbage")
	b := NewBatches(rdb)
	n, err := b.MigrateLegacy(ctx)
	if err != nil || n != 1 {
		t.Fatalf("migrated %d err %v", n, err)
	}
	if v := mr.HGet(liveViewsKey, countField("p1", "2026-12-04")); v != "3" {
		t.Fatalf("live field = %q", v)
	}
	if !mr.Exists("analytics:views:p2:2026-12-04") {
		t.Fatal("non-numeric legacy key must be left for inspection")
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
		if err := NewViewBuffer(rdb).Track("p1", "2026-12-17"); err != nil {
			t.Fatal(err)
		}
		if _, _, err := b.Seal(context.Background()); err != nil {
			t.Fatal(err)
		}
	}
	if n, oldest, err := b.PendingSince(context.Background()); n != 2 || !oldest.Equal(sealedAt) || err != nil {
		t.Fatalf("n=%d oldest=%v err=%v", n, oldest, err)
	}
}
