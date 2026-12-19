package handler

import (
	"context"
	"net/http"
	"time"

	"github.com/gin-gonic/gin"
)

type pendingLister interface {
	PendingSince(ctx context.Context) (count int, oldest time.Time, err error)
}

// ViewSync reports batches whose totals post-service has not been sent yet. A batch normally
// lives for a few seconds; an old one means PostgreSQL or RabbitMQ keeps failing.
func ViewSync(batches pendingLister) gin.HandlerFunc {
	return func(c *gin.Context) {
		count, oldest, err := batches.PendingSince(c.Request.Context())
		if err != nil {
			c.JSON(http.StatusServiceUnavailable, gin.H{"error": "redis unavailable"})
			return
		}
		age := 0.0
		if count > 0 {
			age = time.Since(oldest).Seconds()
		}
		c.JSON(http.StatusOK, gin.H{"pendingBatches": count, "oldestPendingAgeSeconds": age})
	}
}
