package buffer

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/redis/go-redis/v9"
)

// sealScript atomically moves the live counters and details into batch keys and
// registers the batch as pending. Anything tracked after the script runs goes to
// fresh live keys (created on the next HINCRBY / RPUSH).
//
// KEYS: liveViews, liveDetails, batchViews, batchDetails, pending. ARGV: batchID.
var sealScript = redis.NewScript(`
local moved = 0
if redis.call('EXISTS', KEYS[1]) == 1 then
  redis.call('RENAME', KEYS[1], KEYS[3])
  moved = 1
end
if redis.call('EXISTS', KEYS[2]) == 1 then
  redis.call('RENAME', KEYS[2], KEYS[4])
  moved = 1
end
if moved == 1 then
  redis.call('SADD', KEYS[5], ARGV[1])
end
return moved
`)

// legacyScript atomically moves one pre-batch counter key into the live hash.
// KEYS: legacyKey, liveViews. ARGV: hash field.
var legacyScript = redis.NewScript(`
local v = redis.call('GET', KEYS[1])
if not v then return 0 end
local n = tonumber(v)
if not n then return -1 end
redis.call('DEL', KEYS[1])
if n > 0 then redis.call('HINCRBY', KEYS[2], ARGV[1], n) end
return n
`)

type CountEntry struct {
	PostID string
	Date   string
	Views  int64
}

// Batch is an immutable, sealed snapshot of buffered analytics.
type Batch struct {
	ID      string
	Counts  []CountEntry
	Details []ViewDetail
	// Malformed counts entries that could not be decoded (skipped).
	Malformed int
}

func (b *Batch) Empty() bool { return len(b.Counts) == 0 && len(b.Details) == 0 }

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

// Seal moves the live buffers into a new pending batch. ok is false when there
// was nothing to seal.
func (b *Batches) Seal(ctx context.Context) (id string, ok bool, err error) {
	id, err = b.newID()
	if err != nil {
		return "", false, err
	}
	moved, err := sealScript.Run(ctx, b.rdb,
		[]string{liveViewsKey, liveDetailsKey, batchViewsKey(id), batchDetailsKey(id), pendingBatchesKey},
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
	pipe := b.rdb.Pipeline()
	countsCmd := pipe.HGetAll(ctx, batchViewsKey(id))
	detailsCmd := pipe.LRange(ctx, batchDetailsKey(id), 0, -1)
	if _, err := pipe.Exec(ctx); err != nil && err != redis.Nil {
		return nil, err
	}

	batch := &Batch{ID: id}
	for field, raw := range countsCmd.Val() {
		postID, date, ok := parseCountField(field)
		n, err := strconv.ParseInt(raw, 10, 64)
		if !ok || err != nil {
			batch.Malformed++
			continue
		}
		if n <= 0 {
			continue
		}
		batch.Counts = append(batch.Counts, CountEntry{PostID: postID, Date: date, Views: n})
	}
	sort.Slice(batch.Counts, func(i, j int) bool {
		if batch.Counts[i].PostID != batch.Counts[j].PostID {
			return batch.Counts[i].PostID < batch.Counts[j].PostID
		}
		return batch.Counts[i].Date < batch.Counts[j].Date
	})
	for _, raw := range detailsCmd.Val() {
		d, err := decodeDetail(raw)
		if err != nil {
			batch.Malformed++
			continue
		}
		batch.Details = append(batch.Details, d)
	}
	return batch, nil
}

// Ack deletes a batch after it has been committed to the DB. Atomic, idempotent.
func (b *Batches) Ack(ctx context.Context, id string) error {
	_, err := b.rdb.TxPipelined(ctx, func(p redis.Pipeliner) error {
		p.Del(ctx, batchViewsKey(id), batchDetailsKey(id))
		p.SRem(ctx, pendingBatchesKey, id)
		return nil
	})
	return err
}

// MigrateLegacy moves counters written in the pre-batch format
// (analytics:views:{postId}:{date}, e.g. by an old instance during a rolling
// deploy) into the live hash. Each key is moved atomically, so a concurrent old
// instance doing GETDEL on the same key cannot double count it.
func (b *Batches) MigrateLegacy(ctx context.Context) (int, error) {
	moved := 0
	iter := b.rdb.Scan(ctx, 0, legacyViewPattern, 500).Iterator()
	for iter.Next(ctx) {
		key := iter.Val()
		parts := strings.Split(key, ":")
		if len(parts) != 4 {
			continue
		}
		n, err := legacyScript.Run(ctx, b.rdb, []string{key, liveViewsKey}, countField(parts[2], parts[3])).Int64()
		if err != nil {
			return moved, fmt.Errorf("migrate legacy key %s: %w", key, err)
		}
		if n > 0 {
			moved++
		}
	}
	return moved, iter.Err()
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
