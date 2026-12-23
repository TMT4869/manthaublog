package router

import (
	"api-gateway/config"
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/redis/go-redis/v9"
)

// currentRoles answers the gateway's "auth:role:{id}" lookups in place of Redis.
type currentRoles map[string]string

func (h currentRoles) DialHook(next redis.DialHook) redis.DialHook { return next }
func (h currentRoles) ProcessPipelineHook(next redis.ProcessPipelineHook) redis.ProcessPipelineHook {
	return next
}
func (h currentRoles) ProcessHook(next redis.ProcessHook) redis.ProcessHook {
	return func(ctx context.Context, cmd redis.Cmder) error {
		get, ok := cmd.(*redis.StringCmd)
		if !ok || cmd.Name() != "get" {
			return next(ctx, cmd)
		}
		role, found := h[cmd.Args()[1].(string)]
		if !found {
			get.SetErr(redis.Nil)
			return redis.Nil
		}
		get.SetVal(role)
		return nil
	}
}

// signedInGateway starts a gateway in front of an echo service, and signs tokens for it.
func signedInGateway(t *testing.T, roles currentRoles) (url string, sign func(user, role string) string) {
	t.Helper()
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	encode := base64.RawURLEncoding.EncodeToString
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/jwks" {
			_ = json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{{
				"kty": "RSA", "kid": "test", "use": "sig", "alg": "RS256",
				"n": encode(key.N.Bytes()), "e": encode(big.NewInt(int64(key.E)).Bytes()),
			}}})
			return
		}
		w.Header().Set("X-Test-Path", r.URL.RequestURI())
		w.Header().Set("X-Test-User", r.Header.Get("X-User-ID"))
		w.Header().Set("X-Test-Role", r.Header.Get("X-User-Role"))
		w.Header().Set("X-Test-Authorization", r.Header.Get("Authorization"))
	}))
	t.Cleanup(upstream.Close)
	redisClient := redis.NewClient(&redis.Options{
		Addr: "127.0.0.1:0", DialTimeout: 25 * time.Millisecond, DialerRetries: 1, MaxRetries: -1,
	})
	if roles != nil {
		redisClient.AddHook(roles)
	}
	t.Cleanup(func() { _ = redisClient.Close() })
	gateway := httptest.NewServer(Setup(redisClient, &config.Config{
		AuthServiceURL: upstream.URL, UserServiceURL: upstream.URL,
		PostServiceURL:   upstream.URL,
		SearchServiceURL: upstream.URL, NotificationServiceURL: upstream.URL,
		AnalyticsServiceURL: upstream.URL, MediaServiceURL: upstream.URL,
		JWKSURI: upstream.URL + "/jwks",
	}))
	t.Cleanup(gateway.Close)

	return gateway.URL, func(user, role string) string {
		token := jwt.NewWithClaims(jwt.SigningMethodRS256, jwt.MapClaims{
			"sub": user, "role": role, "exp": time.Now().Add(time.Minute).Unix(),
		})
		token.Header["kid"] = "test"
		signed, err := token.SignedString(key)
		if err != nil {
			t.Fatal(err)
		}
		return signed
	}
}

func call(t *testing.T, method, url, token string) *http.Response {
	t.Helper()
	request, err := http.NewRequestWithContext(t.Context(), method, url, nil)
	if err != nil {
		t.Fatal(err)
	}
	if token != "" {
		request.Header.Set("Authorization", "Bearer "+token)
	}
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	_ = response.Body.Close()
	return response
}

func TestRoleRoutes(t *testing.T) {
	gateway, sign := signedInGateway(t, nil)
	for _, tt := range []struct {
		method, path string
		allowed      string
	}{
		{http.MethodGet, "/api/me", "READER AUTHOR EDITOR ADMIN"},
		{http.MethodGet, "/api/admin/posts/pending", "EDITOR ADMIN"},
		{http.MethodPost, "/api/admin/posts/1/approve", "EDITOR ADMIN"},
		{http.MethodPost, "/api/admin/categories", "ADMIN"},
		{http.MethodDelete, "/api/admin/categories/news", "ADMIN"},
		{http.MethodGet, "/api/admin/users?query=a", "ADMIN"},
		{http.MethodPatch, "/api/admin/users/1/role", "ADMIN"},
	} {
		for _, role := range []string{"READER", "AUTHOR", "EDITOR", "ADMIN", "USER", "SUPER_ADMIN", ""} {
			want := http.StatusForbidden
			if role != "" && slices.Contains(strings.Fields(tt.allowed), role) {
				want = http.StatusOK
			}
			if tt.path == "/api/me" {
				want = http.StatusOK
			}
			if got := call(t, tt.method, gateway+tt.path, sign("u", role)).StatusCode; got != want {
				t.Errorf("%s %s as %q = %d, want %d", tt.method, tt.path, role, got, want)
			}
		}
	}
}

// After a role change every older token is refused; one with the new role works at once.
func TestRoleChangeRevokesOlderTokens(t *testing.T) {
	gateway, sign := signedInGateway(t, currentRoles{"auth:role:changed": "READER"})
	for _, tt := range []struct {
		user, role, path string
		want             int
	}{
		{"changed", "ADMIN", "/api/admin/users", http.StatusUnauthorized},
		{"changed", "AUTHOR", "/api/me", http.StatusUnauthorized},
		{"changed", "AUTHOR", "/api/users/me", http.StatusUnauthorized},
		{"changed", "AUTHOR", "/ws", http.StatusUnauthorized},
		{"changed", "READER", "/api/me", http.StatusOK},
		{"other", "ADMIN", "/api/admin/users", http.StatusOK},
	} {
		if got := call(t, http.MethodGet, gateway+tt.path, sign(tt.user, tt.role)).StatusCode; got != tt.want {
			t.Errorf("%s as %s/%s = %d, want %d", tt.path, tt.user, tt.role, got, tt.want)
		}
	}
	// Public pages keep working, but the old role opens no drafts.
	for user, wantRole := range map[string]string{"changed": "", "other": "ADMIN"} {
		response := call(t, http.MethodGet, gateway+"/api/posts/a-draft", sign(user, "ADMIN"))
		if response.StatusCode != http.StatusOK || response.Header.Get("X-Test-Role") != wantRole ||
			(response.Header.Get("X-Test-Authorization") == "") != (wantRole == "") {
			t.Errorf("draft as %s: %d %v", user, response.StatusCode, response.Header)
		}
	}
}

// Signed-in requests must reach the service on the exact path, with the identity from the token.
func TestSignedInRoutes(t *testing.T) {
	gateway, sign := signedInGateway(t, nil)
	signed := sign("user-1", "READER")
	client := &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}}

	for _, tt := range []struct {
		name, path, bearer, upstreamPath, user string
	}{
		{"notification list is not redirected", "/api/notifications?limit=50", signed, "/api/notifications?limit=50", "user-1"},
		{"own posts", "/api/posts/mine", signed, "/api/posts/mine", "user-1"},
		{"saved posts", "/api/me/bookmarks?limit=5", signed, "/api/me/bookmarks?limit=5", "user-1"},
		{"saved state of a post", "/api/me/bookmarks/1", signed, "/api/me/bookmarks/1", "user-1"},
		{"reading history", "/api/me/history", signed, "/api/me/history", "user-1"},
		{"statistics of a post", "/api/analytics/posts/1/daily?days=7", signed, "/api/analytics/posts/1/daily?days=7", "user-1"},
		{"own profile", "/api/users/me", signed, "/api/users/me", "user-1"},
		{"websocket token is not forwarded in the URL", "/ws?token=" + signed, "", "/ws", "user-1"},
		{"author page, signed in", "/api/authors/jane", signed, "/api/authors/jane", "user-1"},
		{"author page with a stale token", "/api/authors/jane", "expired", "/api/authors/jane", ""},
		{"a guest cannot claim an identity", "/api/authors/jane", "", "/api/authors/jane", ""},
	} {
		t.Run(tt.name, func(t *testing.T) {
			request, err := http.NewRequestWithContext(t.Context(), http.MethodGet, gateway+tt.path, nil)
			if err != nil {
				t.Fatal(err)
			}
			request.Header.Set("X-User-ID", "forged")
			if tt.bearer != "" {
				request.Header.Set("Authorization", "Bearer "+tt.bearer)
			}
			response, err := client.Do(request)
			if err != nil {
				t.Fatal(err)
			}
			defer response.Body.Close()
			if response.StatusCode != http.StatusOK {
				t.Fatalf("status = %d", response.StatusCode)
			}
			if got := response.Header.Get("X-Test-Path"); got != tt.upstreamPath {
				t.Fatalf("upstream path = %q, want %q", got, tt.upstreamPath)
			}
			if got := response.Header.Get("X-Test-User"); got != tt.user {
				t.Fatalf("upstream user = %q, want %q", got, tt.user)
			}
		})
	}
}

// A refused upload must get its answer, not a connection closed while the body is still being sent.
func TestRefusedUploadGetsItsAnswer(t *testing.T) {
	gateway, _ := signedInGateway(t, nil)
	image := bytes.Repeat([]byte("x"), 5<<20)
	for range 20 {
		request, err := http.NewRequestWithContext(t.Context(), http.MethodPost, gateway+"/api/media/upload", bytes.NewReader(image))
		if err != nil {
			t.Fatal(err)
		}
		request.Header.Set("Authorization", "Bearer expired")
		// A client that reads only after sending everything, like most HTTP libraries.
		connection, err := net.Dial("tcp", request.URL.Host)
		if err != nil {
			t.Fatal(err)
		}
		if err := request.Write(connection); err != nil {
			t.Fatalf("the connection was closed during the upload: %v", err)
		}
		response, err := http.ReadResponse(bufio.NewReader(connection), request)
		if err != nil {
			t.Fatalf("no answer: %v", err)
		}
		connection.Close()
		if response.StatusCode != http.StatusUnauthorized {
			t.Fatalf("status = %d", response.StatusCode)
		}
	}
}
