package buffer

import (
	"context"

	"github.com/redis/go-redis/v9"
)

var ctx = context.Background()

// ViewBuffer counts views in a single live Redis hash. The hash is moved
// atomically into a batch by Batches.Seal, so views tracked while a flush is
// in progress land in a fresh live hash and are counted exactly once.
type ViewBuffer struct {
	rdb *redis.Client
}

func NewViewBuffer(rdb *redis.Client) *ViewBuffer {
	return &ViewBuffer{rdb: rdb}
}

func (b *ViewBuffer) Track(postID, date string) error {
	return b.rdb.HIncrBy(ctx, liveViewsKey, countField(postID, date), 1).Err()
}
