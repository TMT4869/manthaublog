package client

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestAdminsDistinguishesEmptyFromFailure(t *testing.T) {
	cases := map[string]struct {
		status  int
		body    string
		wantErr bool
	}{
		"nobody is valid":       {200, `{"userIds":[]}`, false},
		"server error is error": {503, `oops`, true},
		"bad json is error":     {200, `{"userIds":`, true},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(tc.status)
				_, _ = w.Write([]byte(tc.body))
			}))
			defer srv.Close()
			ids, err := New(srv.URL, "").Admins(context.Background())
			if (err != nil) != tc.wantErr || len(ids) != 0 {
				t.Fatalf("ids=%v err=%v, wantErr %v", ids, err, tc.wantErr)
			}
		})
	}
}

func TestAdminsUsesAuthService(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/internal/users/admins" {
			t.Errorf("path %s", r.URL.Path)
		}
		_, _ = w.Write([]byte(`{"userIds":["a1"]}`))
	}))
	defer srv.Close()
	ids, err := New(srv.URL, "").Admins(context.Background())
	if err != nil || len(ids) != 1 {
		t.Fatalf("ids=%v err=%v", ids, err)
	}
}

func TestSendsServiceToken(t *testing.T) {
	var got string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got = r.Header.Get("X-Internal-Token")
		_, _ = w.Write([]byte(`{"userIds":[]}`))
	}))
	defer srv.Close()

	if _, err := New(srv.URL, "s3cret").Admins(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got != "s3cret" {
		t.Fatalf("X-Internal-Token = %q", got)
	}
}
