package hub

import (
	"context"

	"github.com/gorilla/websocket"
	"github.com/redis/go-redis/v9"
	"go.uber.org/zap"
)

// Hub forwards a user's notifications from Redis to their WebSocket connections.
type Hub struct {
	rdb    *redis.Client
	logger *zap.Logger
}

func New(rdb *redis.Client, logger *zap.Logger) *Hub {
	return &Hub{rdb: rdb, logger: logger}
}

// Serve writes the user's notifications to conn until ctx is done or a write fails. Each
// connection has its own subscription, so several tabs of one user do not affect each other.
func (h *Hub) Serve(ctx context.Context, userID string, conn *websocket.Conn) {
	sub := h.rdb.Subscribe(ctx, "notifications:"+userID)
	defer sub.Close()

	messages := sub.Channel()
	for {
		select {
		case <-ctx.Done():
			return
		case msg, ok := <-messages:
			if !ok {
				return
			}
			if err := conn.WriteMessage(websocket.TextMessage, []byte(msg.Payload)); err != nil {
				h.logger.Warn("ws write error", zap.String("userID", userID), zap.Error(err))
				_ = conn.Close() // ends the read loop too
				return
			}
		}
	}
}
