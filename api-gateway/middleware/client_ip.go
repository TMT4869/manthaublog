package middleware

import "github.com/gin-gonic/gin"

// ClientIP tells the services who the client is, replacing whatever the client sent itself.
func ClientIP() gin.HandlerFunc {
	return func(c *gin.Context) {
		c.Request.Header.Set("X-Real-IP", c.ClientIP())
		c.Next()
	}
}
