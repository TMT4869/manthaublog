package router

import (
	"api-gateway/config"
	"api-gateway/middleware"
	"api-gateway/proxy"
	"net/http"

	"github.com/gin-gonic/gin"
	"github.com/redis/go-redis/v9"
)

func Setup(rdb *redis.Client, cfg *config.Config) *gin.Engine {
	r := gin.New()
	// The rate limit and the logs use the client's address. Pages are rendered by the frontend
	// server, which passes the reader's address on; nobody else may choose their own.
	r.RemoteIPHeaders = []string{"X-Forwarded-For"}
	if err := r.SetTrustedProxies(cfg.TrustedProxies); err != nil {
		panic("TRUSTED_PROXIES: " + err.Error())
	}
	r.Use(middleware.ClientIP())
	r.Use(middleware.Logger())
	r.Use(middleware.CORS())
	r.Use(middleware.DrainRefused())

	// Public routes — no JWT required
	r.Any("/auth/*path", proxy.NewReverseProxy(cfg.AuthServiceURL))
	r.GET("/api/categories", proxy.NewReverseProxy(cfg.PostServiceURL))
	r.GET("/api/categories/*path", proxy.NewReverseProxy(cfg.PostServiceURL))
	// The post service verifies the JWT for non-public posts and serves published posts to guests.
	posts := proxy.NewReverseProxy(cfg.PostServiceURL)
	publicRateLimit := middleware.RateLimitMiddleware(rdb)
	r.GET("/api/posts", publicRateLimit, posts)
	r.GET("/api/tags", publicRateLimit, posts)
	r.GET("/api/tags/:slug/posts", publicRateLimit, posts)
	search := proxy.NewReverseProxy(cfg.SearchServiceURL)
	r.GET("/api/search", publicRateLimit, search)
	r.GET("/api/search/suggestions", publicRateLimit, search)

	jwkCache := middleware.NewJWKCache(cfg.JWKSURI)
	// Drafts are visible to their author and to reviewers, so a revoked role must not count here.
	r.GET("/api/posts/:slug", middleware.OptionalAuth(jwkCache, rdb), posts)

	// Guests read author pages; an administrator also sees a banned author.
	users := proxy.NewReverseProxy(cfg.UserServiceURL)
	r.GET("/api/authors", publicRateLimit, users)
	r.GET("/api/authors/:username", middleware.OptionalAuth(jwkCache, rdb), users)

	// Public totals per author. Statistics of a single post need an account.
	analytics := proxy.NewReverseProxy(cfg.AnalyticsServiceURL)
	r.GET("/api/analytics/authors/ranking", publicRateLimit, analytics)
	r.GET("/api/analytics/authors/:id/stats", publicRateLimit, analytics)

	// Realtime notifications. Browsers cannot set headers on a WebSocket, so the token is in the query.
	r.GET("/ws", publicRateLimit, middleware.WebSocketAuth(jwkCache, rdb), proxy.NewReverseProxy(cfg.NotificationServiceURL))

	// Protected routes
	protected := r.Group("/api")
	protected.Use(middleware.JWTMiddleware(jwkCache, rdb))
	protected.Use(middleware.RateLimitMiddleware(rdb))
	{
		protected.GET("/me", proxy.NewReverseProxy(cfg.AuthServiceURL))
		// The reader's own library.
		protected.GET("/me/bookmarks", posts)
		protected.Match([]string{http.MethodGet, http.MethodPut, http.MethodDelete}, "/me/bookmarks/:postId", posts)
		protected.Match([]string{http.MethodGet, http.MethodDelete}, "/me/history", posts)
		protected.PUT("/me/history/:postId", posts)
		protected.Match([]string{http.MethodGet, http.MethodPut}, "/users/me", users)
		protected.DELETE("/users/:id", users)
		protected.PATCH("/users/:id/ban", users)
		protected.PATCH("/users/:id/unban", users)
		protected.GET("/posts/mine", posts)
		protected.POST("/posts", posts)
		protected.Match([]string{
			http.MethodPost, http.MethodPut, http.MethodPatch, http.MethodDelete,
			http.MethodHead, http.MethodOptions, http.MethodConnect, http.MethodTrace,
		}, "/posts/*path", posts)
		notifications := proxy.NewReverseProxy(cfg.NotificationServiceURL)
		// Without the bare path gin redirects to "/notifications/", which the service redirects back.
		protected.Any("/notifications", notifications)
		protected.Any("/notifications/*path", notifications)
		protected.POST("/analytics/read-time", analytics)
		protected.GET("/analytics/posts/:id/stats", analytics)
		protected.GET("/analytics/posts/:id/daily", analytics)
		protected.Any("/media/*path", proxy.NewReverseProxy(cfg.MediaServiceURL))
	}

	// Editors only review posts; accounts and categories are for administrators.
	restricted := protected.Group("/admin")
	restricted.Any("/posts/*path", middleware.RequireRole("EDITOR", "ADMIN"), posts)
	admin := restricted.Group("", middleware.RequireRole("ADMIN"))
	{
		admin.Any("/categories", posts)
		admin.Any("/categories/*path", posts)
		accounts := proxy.NewReverseProxy(cfg.AuthServiceURL)
		admin.GET("/users", accounts)
		admin.PATCH("/users/:id/role", accounts)
	}

	return r
}
