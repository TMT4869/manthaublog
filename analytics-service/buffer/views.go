package buffer

import (
	"context"
	"encoding/json"
	"time"

	"github.com/redis/go-redis/v9"
)

// View is one counted view of a post, stored as JSON in Redis until the next flush.
type View struct {
	EventID  string    `json:"e"`
	PostID   string    `json:"p"`
	AuthorID string    `json:"a"`
	ViewerID *string   `json:"v,omitempty"` // nil for guests
	IPHash   *string   `json:"i,omitempty"`
	Referrer *string   `json:"f,omitempty"`
	ViewedAt time.Time `json:"t"`
}

const appendTimeout = 2 * time.Second

// Views collects views in Redis. Batches.Seal moves them atomically into a batch, so views that
// arrive while a flush is in progress wait for the next one.
type Views struct {
	rdb *redis.Client
}

func NewViews(rdb *redis.Client) *Views { return &Views{rdb: rdb} }

// Append stores one view. After an error the caller must keep the view and try again; storing it
// twice is harmless, because the database counts an event ID once.
func (b *Views) Append(v View) error {
	payload, err := json.Marshal(v)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), appendTimeout)
	defer cancel()
	return b.rdb.RPush(ctx, liveViewsKey, payload).Err()
}
