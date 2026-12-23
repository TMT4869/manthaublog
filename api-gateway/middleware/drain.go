package middleware

import (
	"io"

	"github.com/gin-gonic/gin"
)

// More than the largest accepted upload.
const maxDrain = 16 << 20

// DrainRefused reads what is left of the request when it was refused before its body was used.
// Otherwise the connection is closed on a client that is still sending, which then sees a reset
// connection instead of, for example, the 401 that tells it to refresh its token.
func DrainRefused() gin.HandlerFunc {
	return func(c *gin.Context) {
		c.Next()
		if c.IsAborted() && c.Request.Body != nil {
			_, _ = io.CopyN(io.Discard, c.Request.Body, maxDrain)
		}
	}
}
