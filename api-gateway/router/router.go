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
	r.Use(middleware.Logger())
	r.Use(middleware.CORS())

	// Public routes — no JWT required
	r.Any("/auth/*path", proxy.NewReverseProxy(cfg.AuthServiceURL))
	r.GET("/api/categories", proxy.NewReverseProxy(cfg.PostServiceURL))
	r.GET("/api/categories/*path", proxy.NewReverseProxy(cfg.PostServiceURL))
	// The post service verifies the JWT for non-public posts and serves published posts to guests.
	posts := proxy.NewReverseProxy(cfg.PostServiceURL)
	publicRateLimit := middleware.RateLimitMiddleware(rdb)
	r.GET("/api/posts", publicRateLimit, posts)
	r.GET("/api/posts/:slug", publicRateLimit, posts)
	r.GET("/api/tags", publicRateLimit, posts)
	r.GET("/api/tags/:slug/posts", publicRateLimit, posts)
	search := proxy.NewReverseProxy(cfg.SearchServiceURL)
	r.GET("/api/search", publicRateLimit, search)
	r.GET("/api/search/suggestions", publicRateLimit, search)

	jwkCache := middleware.NewJWKCache(cfg.JWKSURI)

	// Protected routes
	protected := r.Group("/api")
	protected.Use(middleware.JWTMiddleware(jwkCache))
	protected.Use(middleware.RateLimitMiddleware(rdb))
	{
		protected.Any("/users/*path", proxy.NewReverseProxy(cfg.UserServiceURL))
		protected.GET("/posts/feed", posts)
		protected.POST("/posts", posts)
		protected.Match([]string{
			http.MethodPost, http.MethodPut, http.MethodPatch, http.MethodDelete,
			http.MethodHead, http.MethodOptions, http.MethodConnect, http.MethodTrace,
		}, "/posts/*path", posts)
		comments := proxy.NewReverseProxy(cfg.CommentServiceURL)
		protected.GET("/comments", comments)
		protected.POST("/comments", comments)
		protected.Any("/comments/*path", comments)
		protected.POST("/reactions", comments)
		protected.DELETE("/reactions", comments)
		protected.Any("/notifications/*path", proxy.NewReverseProxy(cfg.NotificationServiceURL))
		protected.Any("/analytics/*path", proxy.NewReverseProxy(cfg.AnalyticsServiceURL))
		protected.Any("/media/*path", proxy.NewReverseProxy(cfg.MediaServiceURL))
	}

	// Admin-only routes — require role admin/super_admin
	admin := r.Group("/api/admin")
	admin.Use(middleware.JWTMiddleware(jwkCache))
	admin.Use(middleware.RequireRole("admin", "super_admin"))
	admin.Use(middleware.RateLimitMiddleware(rdb))
	{
		admin.Any("/posts/*path", proxy.NewReverseProxy(cfg.PostServiceURL))
		admin.Any("/categories", proxy.NewReverseProxy(cfg.PostServiceURL))
		admin.Any("/categories/*path", proxy.NewReverseProxy(cfg.PostServiceURL))
	}

	return r
}
