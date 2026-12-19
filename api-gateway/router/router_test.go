package router

import (
	"api-gateway/config"
	"encoding/json"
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
		PostServiceURL: upstream.URL, CommentServiceURL: upstream.URL,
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
		{http.MethodGet, "/api/posts/feed", http.StatusUnauthorized},
		{http.MethodPost, "/api/posts", http.StatusUnauthorized},
		{http.MethodPut, "/api/posts/draft", http.StatusUnauthorized},
		{http.MethodGet, "/api/comments?postId=example", http.StatusUnauthorized},
		{http.MethodPost, "/api/comments", http.StatusUnauthorized},
		{http.MethodPut, "/api/comments/example/vote", http.StatusUnauthorized},
		{http.MethodDelete, "/api/comments/example/vote", http.StatusUnauthorized},
		{http.MethodGet, "/api/admin/posts/pending?lang=es", http.StatusUnauthorized},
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

func TestTagAndReactionRoutes(t *testing.T) {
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
	comments := newUpstream("comment-service")
	redisClient := redis.NewClient(&redis.Options{
		Addr: "127.0.0.1:0", DialTimeout: 25 * time.Millisecond,
		DialerRetries: 1, MaxRetries: -1,
	})
	t.Cleanup(func() { _ = redisClient.Close() })
	gateway := httptest.NewServer(Setup(redisClient, &config.Config{
		AuthServiceURL: other.URL, UserServiceURL: other.URL,
		PostServiceURL: posts.URL, CommentServiceURL: comments.URL,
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
		// Reactions require a signed-in user.
		{http.MethodPost, "/api/reactions", http.StatusUnauthorized, ""},
		{http.MethodDelete, "/api/reactions", http.StatusUnauthorized, ""},
		{http.MethodGet, "/api/reactions", http.StatusNotFound, ""},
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
			if tt.status == http.StatusUnauthorized {
				var body struct {
					Error string `json:"error"`
				}
				if err := json.NewDecoder(response.Body).Decode(&body); err != nil {
					t.Fatal(err)
				}
				if body.Error != "missing token" {
					t.Fatalf("error = %q, want %q", body.Error, "missing token")
				}
			}
		})
	}
}
