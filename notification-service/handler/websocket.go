package handler

import (
	"context"
	"github.com/gin-gonic/gin"
	"github.com/gorilla/websocket"
	"go.uber.org/zap"
	"net/http"
)

var upgrader = websocket.Upgrader{
	CheckOrigin: func(r *http.Request) bool { return true },
}

// GET /ws — upgrade to WebSocket; RequireUserID middleware must run first.
func (h *Handler) WebSocket(c *gin.Context) {
	conn, err := upgrader.Upgrade(c.Writer, c.Request, nil)
	if err != nil {
		h.logger.Error("ws upgrade failed", zap.Error(err))
		return
	}
	defer conn.Close()

	// Not the request's context: the connection has been taken over from the HTTP server.
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go h.hub.Serve(ctx, c.GetString(ctxUserID), conn)

	for {
		if _, _, err := conn.ReadMessage(); err != nil {
			return
		}
	}
}
