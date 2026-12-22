package handler

import (
	"crypto/subtle"
	"net/http"

	"github.com/gin-gonic/gin"
)

// RequireInternalToken guards internal routes with the shared INTERNAL_API_TOKEN.
// A blank token leaves the check off.
func RequireInternalToken(token string) gin.HandlerFunc {
	return func(c *gin.Context) {
		if token != "" && subtle.ConstantTimeCompare([]byte(c.GetHeader("X-Internal-Token")), []byte(token)) != 1 {
			c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"error": "missing or wrong service token"})
			return
		}
		c.Next()
	}
}
