package middleware

import (
	"regexp"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"go.uber.org/zap"
)

var validID = regexp.MustCompile(`^[A-Za-z0-9-]{1,64}$`)

func Logger() gin.HandlerFunc {
	logger, _ := zap.NewProduction()
	return func(c *gin.Context) {
		// The trace id is always ours. The request id may come from the client, to match its logs.
		traceID := uuid.New().String()
		requestID := c.GetHeader("X-Request-ID")
		if !validID.MatchString(requestID) {
			requestID = traceID
		}
		c.Set("trace_id", traceID)
		c.Request.Header.Set("X-Trace-ID", traceID)
		c.Request.Header.Set("X-Request-ID", requestID)
		c.Header("X-Trace-ID", traceID)
		c.Header("X-Request-ID", requestID)

		start := time.Now()
		c.Next()

		logger.Info("request",
			zap.String("traceId", traceID),
			zap.String("requestId", requestID),
			zap.String("method", c.Request.Method),
			zap.String("path", c.Request.URL.Path),
			zap.Int("status", c.Writer.Status()),
			zap.Duration("latency", time.Since(start)),
			zap.String("ip", c.ClientIP()),
		)
	}
}
