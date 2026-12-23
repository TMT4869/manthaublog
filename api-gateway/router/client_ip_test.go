package router

import (
	"api-gateway/config"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/redis/go-redis/v9"
)

func TestClientIP(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Test-IP", r.Header.Get("X-Real-IP"))
	}))
	t.Cleanup(upstream.Close)
	redisClient := redis.NewClient(&redis.Options{
		Addr: "127.0.0.1:0", DialTimeout: 25 * time.Millisecond, DialerRetries: 1, MaxRetries: -1,
	})
	t.Cleanup(func() { _ = redisClient.Close() })

	for _, tt := range []struct {
		name      string
		trusted   []string
		forwarded string
		want      string
	}{
		{"reader's address from the frontend", []string{"127.0.0.0/8"}, "203.0.113.7", "203.0.113.7"},
		{"only the part added by the proxy counts", []string{"127.0.0.0/8"}, "1.1.1.1, 203.0.113.7", "203.0.113.7"},
		{"untrusted clients cannot choose an address", []string{"10.0.0.0/8"}, "203.0.113.7", "127.0.0.1"},
		{"no header", []string{"127.0.0.0/8"}, "", "127.0.0.1"},
	} {
		t.Run(tt.name, func(t *testing.T) {
			gateway := httptest.NewServer(Setup(redisClient, &config.Config{
				AuthServiceURL: upstream.URL, UserServiceURL: upstream.URL,
				PostServiceURL:   upstream.URL,
				SearchServiceURL: upstream.URL, NotificationServiceURL: upstream.URL,
				AnalyticsServiceURL: upstream.URL, MediaServiceURL: upstream.URL,
				TrustedProxies: tt.trusted,
			}))
			defer gateway.Close()
			request, err := http.NewRequestWithContext(t.Context(), http.MethodGet, gateway.URL+"/api/posts", nil)
			if err != nil {
				t.Fatal(err)
			}
			request.Header.Set("X-Real-IP", "9.9.9.9")
			if tt.forwarded != "" {
				request.Header.Set("X-Forwarded-For", tt.forwarded)
			}
			response, err := gateway.Client().Do(request)
			if err != nil {
				t.Fatal(err)
			}
			defer response.Body.Close()
			if got := response.Header.Get("X-Test-IP"); got != tt.want {
				t.Fatalf("client IP = %q, want %q", got, tt.want)
			}
		})
	}
}
