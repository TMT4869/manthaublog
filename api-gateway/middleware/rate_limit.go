package middleware

import (
	"context"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/redis/go-redis/v9"
)

var rctx = context.Background()

func RateLimitMiddleware(rdb *redis.Client) gin.HandlerFunc {
	return func(c *gin.Context) {
		if withinRateLimit(c, rdb) {
			c.Next()
		}
	}
}

// withinRateLimit counts the request against the client's IP, or aborts with 429.
func withinRateLimit(c *gin.Context, rdb *redis.Client) bool {
	key := "rate:" + c.ClientIP()
	count, _ := rdb.Incr(rctx, key).Result()
	if count == 1 {
		rdb.Expire(rctx, key, time.Minute)
	}
	if count > 100 {
		c.AbortWithStatusJSON(429, gin.H{"error": "rate limit exceeded"})
		return false
	}
	return true
}
