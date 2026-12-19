package buffer

import (
	"context"
	"encoding/json"
	"sync"
	"time"

	"github.com/redis/go-redis/v9"
)

type ViewDetail struct {
	PostID          string
	ViewerID        *string
	IPHash          *string
	ReadTimeSeconds int
	Referrer        *string
	ViewedAt        time.Time
}

// wireDetail is the JSON stored in Redis lists.
type wireDetail struct {
	PostID          string    `json:"p"`
	ViewerID        *string   `json:"v,omitempty"`
	IPHash          *string   `json:"i,omitempty"`
	ReadTimeSeconds int       `json:"r,omitempty"`
	Referrer        *string   `json:"f,omitempty"`
	ViewedAt        time.Time `json:"t"`
}

func encodeDetail(d ViewDetail) ([]byte, error) {
	return json.Marshal(wireDetail(d))
}

func decodeDetail(s string) (ViewDetail, error) {
	var w wireDetail
	err := json.Unmarshal([]byte(s), &w)
	return ViewDetail(w), err
}

// maxFallbackDetails bounds memory used when Redis is unreachable.
const maxFallbackDetails = 100_000

const appendTimeout = 2 * time.Second

// DetailBuffer stores per-view details durably in Redis (live list), sealed and
// applied together with the counters of the same batch, in the same DB
// transaction.
//
// Guarantee: a detail whose RPUSH succeeded is written to post_views exactly
// once (it survives process crashes and DB outages, like the counters). If Redis
// rejects the RPUSH, the detail is held in an in-process fallback (bounded by
// maxFallbackDetails) and re-pushed on the next flush tick or on graceful
// shutdown; details still held in that fallback are lost if the process dies
// abruptly, and details beyond the bound are dropped (counted in Dropped).
// Append has no error return (consumer contract), so the RabbitMQ message is
// acked in that case: details are best-effort only while Redis is down.
type DetailBuffer struct {
	rdb *redis.Client

	mu       sync.Mutex
	fallback [][]byte
	dropped  int64
}

func NewDetailBuffer(rdb *redis.Client) *DetailBuffer {
	return &DetailBuffer{rdb: rdb}
}

func (b *DetailBuffer) Append(d ViewDetail) {
	payload, err := encodeDetail(d)
	if err != nil {
		b.mu.Lock()
		b.dropped++
		b.mu.Unlock()
		return
	}
	c, cancel := context.WithTimeout(context.Background(), appendTimeout)
	defer cancel()
	if err := b.rdb.RPush(c, liveDetailsKey, payload).Err(); err == nil {
		return
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if len(b.fallback) >= maxFallbackDetails {
		b.dropped++
		return
	}
	b.fallback = append(b.fallback, payload)
}

// Spill pushes details held in memory (because Redis was unavailable) into the
// live Redis list. On error they stay in memory for the next attempt.
func (b *DetailBuffer) Spill(ctx context.Context) (int, error) {
	b.mu.Lock()
	pending := append([][]byte(nil), b.fallback...)
	b.mu.Unlock()
	if len(pending) == 0 {
		return 0, nil
	}
	args := make([]interface{}, len(pending))
	for i, p := range pending {
		args[i] = p
	}
	if err := b.rdb.RPush(ctx, liveDetailsKey, args...).Err(); err != nil {
		return 0, err
	}
	b.mu.Lock()
	// Only Append mutates fallback concurrently and it only appends, so the
	// first len(pending) entries are exactly the ones just pushed.
	b.fallback = append([][]byte(nil), b.fallback[len(pending):]...)
	b.mu.Unlock()
	return len(pending), nil
}

// Held returns the number of details waiting in memory for Redis.
func (b *DetailBuffer) Held() int {
	b.mu.Lock()
	defer b.mu.Unlock()
	return len(b.fallback)
}

// Dropped returns the number of details lost (fallback full or unencodable).
func (b *DetailBuffer) Dropped() int64 {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.dropped
}
