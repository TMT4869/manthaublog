package buffer

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/redis/go-redis/v9"
)

// sealScript atomically moves the live views into a batch key and registers the batch as pending.
// Views tracked after the script runs go to a fresh live list.
//
// KEYS: liveViews, batchViews, pending. ARGV: batchID.
var sealScript = redis.NewScript(`
if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
redis.call('RENAME', KEYS[1], KEYS[2])
redis.call('SADD', KEYS[3], ARGV[1])
return 1
`)

// Batch is an immutable, sealed list of views.
type Batch struct {
	ID    string
	Views []View
	// Malformed counts entries that could not be decoded (skipped).
	Malformed int
}

// Batches manages the sealed-batch lifecycle in Redis:
// Seal -> (Pending/Load) -> apply to DB -> Ack.
type Batches struct {
	rdb *redis.Client
	now func() time.Time

	mu   sync.Mutex
	last time.Time
}

func NewBatches(rdb *redis.Client) *Batches {
	return &Batches{rdb: rdb, now: time.Now}
}

// Batch ids start with this UTC time of sealing.
const idTimeFormat = "20060102T150405.000000000Z"

func (b *Batches) newID() (string, error) {
	var r [4]byte
	if _, err := rand.Read(r[:]); err != nil {
		return "", err
	}
	// Lexically sortable by creation time; strictly increasing within a process
	// even when the clock is coarse (e.g. Windows).
	b.mu.Lock()
	t := b.now().UTC()
	if !t.After(b.last) {
		t = b.last.Add(time.Nanosecond)
	}
	b.last = t
	b.mu.Unlock()
	return t.Format(idTimeFormat) + "-" + hex.EncodeToString(r[:]), nil
}

// Seal moves the live views into a new pending batch. ok is false when there
// was nothing to seal.
func (b *Batches) Seal(ctx context.Context) (id string, ok bool, err error) {
	id, err = b.newID()
	if err != nil {
		return "", false, err
	}
	moved, err := sealScript.Run(ctx, b.rdb,
		[]string{liveViewsKey, batchViewsKey(id), pendingBatchesKey},
		id,
	).Int()
	if err != nil {
		return "", false, err
	}
	return id, moved == 1, nil
}

// Pending returns all sealed, not yet acknowledged batch IDs, oldest first.
func (b *Batches) Pending(ctx context.Context) ([]string, error) {
	ids, err := b.rdb.SMembers(ctx, pendingBatchesKey).Result()
	if err != nil {
		return nil, err
	}
	sort.Strings(ids)
	return ids, nil
}

// Load reads a sealed batch. Sealed keys are never written again, so repeated
// loads return the same content.
func (b *Batches) Load(ctx context.Context, id string) (*Batch, error) {
	entries, err := b.rdb.LRange(ctx, batchViewsKey(id), 0, -1).Result()
	if err != nil {
		return nil, err
	}
	batch := &Batch{ID: id}
	for _, raw := range entries {
		var v View
		if err := json.Unmarshal([]byte(raw), &v); err != nil {
			batch.Malformed++
			continue
		}
		batch.Views = append(batch.Views, v)
	}
	return batch, nil
}

// Ack deletes a batch after it has been committed to the DB. Atomic, idempotent.
func (b *Batches) Ack(ctx context.Context, id string) error {
	_, err := b.rdb.TxPipelined(ctx, func(p redis.Pipeliner) error {
		p.Del(ctx, batchViewsKey(id))
		p.SRem(ctx, pendingBatchesKey, id)
		return nil
	})
	return err
}

// PendingSince returns the number of pending batches and when the oldest one was sealed.
func (b *Batches) PendingSince(ctx context.Context) (count int, oldest time.Time, err error) {
	ids, err := b.Pending(ctx)
	if err != nil || len(ids) == 0 {
		return 0, time.Time{}, err
	}
	stamp, _, _ := strings.Cut(ids[0], "-")
	oldest, err = time.Parse(idTimeFormat, stamp)
	return len(ids), oldest, err
}
