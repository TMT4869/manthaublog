package handler

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/gin-gonic/gin"
)

func TestRequireInternalToken(t *testing.T) {
	gin.SetMode(gin.TestMode)
	for _, c := range []struct {
		configured, sent string
		want             int
	}{
		{"s3cret", "s3cret", 200},
		{"s3cret", "", 401},
		{"s3cret", "wrong", 401},
		{"", "", 200},
	} {
		r := gin.New()
		r.GET("/internal/x", RequireInternalToken(c.configured), func(g *gin.Context) { g.Status(http.StatusOK) })
		req := httptest.NewRequest(http.MethodGet, "/internal/x", nil)
		req.Header.Set("X-Internal-Token", c.sent)
		w := httptest.NewRecorder()
		r.ServeHTTP(w, req)
		if w.Code != c.want {
			t.Errorf("configured %q sent %q: got %d, want %d", c.configured, c.sent, w.Code, c.want)
		}
	}
}
