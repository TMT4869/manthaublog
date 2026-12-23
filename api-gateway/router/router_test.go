package router

import (
	"api-gateway/config"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/redis/go-redis/v9"
)

func TestReaderRoutesAndProtectedPostRoutes(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Test-Path", r.URL.RequestURI())
		w.WriteHeader(http.StatusOK)
	}))
	t.Cleanup(upstream.Close)
	redisClient := redis.NewClient(&redis.Options{
		Addr: "127.0.0.1:0", DialTimeout: 25 * time.Millisecond,
		DialerRetries: 1, MaxRetries: -1,
	})
	t.Cleanup(func() { _ = redisClient.Close() })
	router := Setup(redisClient, &config.Config{
		AuthServiceURL: upstream.URL, UserServiceURL: upstream.URL,
		PostServiceURL:   upstream.URL,
		SearchServiceURL: upstream.URL, NotificationServiceURL: upstream.URL,
		AnalyticsServiceURL: upstream.URL, MediaServiceURL: upstream.URL,
	})
	gateway := httptest.NewServer(router)
	t.Cleanup(gateway.Close)

	for _, tt := range []struct {
		method string
		path   string
		status int
	}{
		{http.MethodGet, "/api/search?q=writing&lang=es", http.StatusOK},
		{http.MethodGet, "/api/search/suggestions?q=writing", http.StatusOK},
		{http.MethodGet, "/api/posts", http.StatusOK},
		{http.MethodGet, "/api/posts/field-guide", http.StatusOK},
		{http.MethodPost, "/api/posts", http.StatusUnauthorized},
		{http.MethodPut, "/api/posts/draft", http.StatusUnauthorized},
		// Comments and reactions no longer exist.
		{http.MethodGet, "/api/comments?postId=example", http.StatusNotFound},
		{http.MethodPost, "/api/comments", http.StatusNotFound},
		{http.MethodPut, "/api/comments/example/vote", http.StatusNotFound},
		{http.MethodPost, "/api/reactions", http.StatusNotFound},
		{http.MethodGet, "/api/admin/posts/pending?lang=es", http.StatusUnauthorized},
		{http.MethodGet, "/api/admin/users", http.StatusUnauthorized},
		{http.MethodGet, "/api/me", http.StatusUnauthorized},
		// Guests read author pages; there is no public profile of any other account.
		{http.MethodGet, "/api/authors?page=1", http.StatusOK},
		{http.MethodGet, "/api/authors/jane", http.StatusOK},
		{http.MethodPut, "/api/authors/jane", http.StatusNotFound},
		{http.MethodGet, "/api/users/jane", http.StatusNotFound},
		{http.MethodGet, "/api/users/me", http.StatusUnauthorized},
		{http.MethodPut, "/api/users/me", http.StatusUnauthorized},
		{http.MethodGet, "/api/users/jane/followers", http.StatusNotFound},
		{http.MethodPatch, "/api/users/1/ban", http.StatusUnauthorized},
		{http.MethodDelete, "/api/users/1", http.StatusUnauthorized},
		{http.MethodGet, "/api/authors?ids=1,2", http.StatusOK},
		{http.MethodGet, "/api/analytics/authors/ranking?month=2026-12&cursor=1_a", http.StatusOK},
		{http.MethodGet, "/api/analytics/authors/1/stats?month=2026-12", http.StatusOK},
		{http.MethodGet, "/api/analytics/posts/1/stats", http.StatusUnauthorized},
		{http.MethodPost, "/api/analytics/read-time", http.StatusUnauthorized},
		{http.MethodGet, "/api/analytics/authors/1", http.StatusNotFound},
		{http.MethodGet, "/api/posts/mine", http.StatusUnauthorized},
		{http.MethodGet, "/api/notifications?limit=50", http.StatusUnauthorized},
		{http.MethodGet, "/ws", http.StatusUnauthorized},
		{http.MethodGet, "/ws?token=not-a-jwt", http.StatusUnauthorized},
	} {
		t.Run(tt.method+" "+tt.path, func(t *testing.T) {
			request, err := http.NewRequestWithContext(t.Context(), tt.method, gateway.URL+tt.path, nil)
			if err != nil {
				t.Fatal(err)
			}
			response, err := gateway.Client().Do(request)
			if err != nil {
				t.Fatal(err)
			}
			defer response.Body.Close()
			if response.StatusCode != tt.status {
				t.Fatalf("status = %d, want %d", response.StatusCode, tt.status)
			}
			if tt.status == http.StatusOK && response.Header.Get("X-Test-Path") != tt.path {
				t.Fatalf("upstream path = %q, want %q", response.Header.Get("X-Test-Path"), tt.path)
			}
		})
	}
}

func TestTagRoutes(t *testing.T) {
	newUpstream := func(name string) *httptest.Server {
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("X-Test-Upstream", name)
			w.Header().Set("X-Test-Method", r.Method)
			w.Header().Set("X-Test-Path", r.URL.RequestURI())
			w.WriteHeader(http.StatusOK)
		}))
		t.Cleanup(server.Close)
		return server
	}
	other := newUpstream("other")
	posts := newUpstream("post-service")
	redisClient := redis.NewClient(&redis.Options{
		Addr: "127.0.0.1:0", DialTimeout: 25 * time.Millisecond,
		DialerRetries: 1, MaxRetries: -1,
	})
	t.Cleanup(func() { _ = redisClient.Close() })
	gateway := httptest.NewServer(Setup(redisClient, &config.Config{
		AuthServiceURL: other.URL, UserServiceURL: other.URL,
		PostServiceURL:   posts.URL,
		SearchServiceURL: other.URL, NotificationServiceURL: other.URL,
		AnalyticsServiceURL: other.URL, MediaServiceURL: other.URL,
		JWKSURI: other.URL + "/.well-known/jwks.json",
	}))
	t.Cleanup(gateway.Close)

	for _, tt := range []struct {
		method   string
		path     string
		status   int
		upstream string
	}{
		// Guest-readable tag APIs go to the post service.
		{http.MethodGet, "/api/tags", http.StatusOK, "post-service"},
		{http.MethodGet, "/api/tags/golang/posts?page=1&size=10", http.StatusOK, "post-service"},
		// Tag writes are not exposed through the gateway.
		{http.MethodPost, "/api/tags", http.StatusNotFound, ""},
		{http.MethodDelete, "/api/tags/golang/posts", http.StatusNotFound, ""},
	} {
		t.Run(tt.method+" "+tt.path, func(t *testing.T) {
			request, err := http.NewRequestWithContext(t.Context(), tt.method, gateway.URL+tt.path, nil)
			if err != nil {
				t.Fatal(err)
			}
			response, err := gateway.Client().Do(request)
			if err != nil {
				t.Fatal(err)
			}
			defer response.Body.Close()
			if response.StatusCode != tt.status {
				t.Fatalf("status = %d, want %d", response.StatusCode, tt.status)
			}
			if got := response.Header.Get("X-Test-Upstream"); got != tt.upstream {
				t.Fatalf("upstream = %q, want %q", got, tt.upstream)
			}
			if tt.upstream != "" {
				if got := response.Header.Get("X-Test-Method"); got != tt.method {
					t.Fatalf("upstream method = %q, want %q", got, tt.method)
				}
				if got := response.Header.Get("X-Test-Path"); got != tt.path {
					t.Fatalf("upstream path = %q, want %q", got, tt.path)
				}
			}
		})
	}
}
