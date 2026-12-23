package handler

import "github.com/gin-gonic/gin"

// RequireContributor accepts the identity headers set by the API gateway. Readers have nothing to
// upload: images belong to posts and author pages.
func RequireContributor() gin.HandlerFunc {
	return func(c *gin.Context) {
		if c.GetHeader("X-User-ID") == "" {
			c.AbortWithStatusJSON(401, gin.H{"error": "missing X-User-ID header"})
			return
		}
		switch c.GetHeader("X-User-Role") {
		case "AUTHOR", "EDITOR", "ADMIN":
			c.Next()
		default:
			c.AbortWithStatusJSON(403, gin.H{"error": "author access required"})
		}
	}
}
