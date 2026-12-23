package middleware

import (
	"net/http"
	"strings"

	"github.com/gin-gonic/gin"
	"github.com/redis/go-redis/v9"
)

// UserRoutes requires a token, except to read a public profile (GET /api/users/{username}).
// There a missing or expired token just means the reader is a guest. All cases are rate limited.
func UserRoutes(jwkCache *JWKCache, rdb *redis.Client) gin.HandlerFunc {
	return func(c *gin.Context) {
		name := strings.TrimPrefix(c.Request.URL.Path, "/api/users/")
		public := c.Request.Method == http.MethodGet && name != "" && name != "me" && !strings.Contains(name, "/")
		if public {
			OptionalAuth(jwkCache, rdb)(c)
			return
		}
		if authenticate(c, jwkCache, rdb) && withinRateLimit(c, rdb) {
			c.Next()
		}
	}
}

// OptionalAuth is for public pages that show more to a signed-in reader. Without a valid token the
// reader is a guest. Rate limited.
func OptionalAuth(jwkCache *JWKCache, rdb *redis.Client) gin.HandlerFunc {
	return func(c *gin.Context) {
		if !withinRateLimit(c, rdb) {
			return
		}
		claims, err := validateJWT(c, extractToken(c), jwkCache, rdb)
		if err != nil {
			// A guest must not be able to claim an identity.
			c.Request.Header.Del("Authorization")
			c.Request.Header.Del("X-User-ID")
			c.Request.Header.Del("X-User-Role")
		} else {
			setIdentity(c, claims)
		}
		c.Next()
	}
}

// WebSocketAuth accepts the access token in the "token" query parameter (or the Authorization
// header), and removes it from the URL before the request is proxied or logged downstream.
func WebSocketAuth(jwkCache *JWKCache, rdb *redis.Client) gin.HandlerFunc {
	authenticate := JWTMiddleware(jwkCache, rdb)
	return func(c *gin.Context) {
		query := c.Request.URL.Query()
		if token := query.Get("token"); token != "" {
			c.Request.Header.Set("Authorization", "Bearer "+token)
			query.Del("token")
			c.Request.URL.RawQuery = query.Encode()
		}
		authenticate(c)
	}
}
