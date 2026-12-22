package client

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestFollowersPageDistinguishesEmptyFromFailure(t *testing.T) {
	cases := map[string]struct {
		status  int
		body    string
		wantErr bool
		wantIDs int
		next    string
	}{
		"empty page is valid":   {200, `{"userIds":[],"nextCursor":null}`, false, 0, ""},
		"page with cursor":      {200, `{"userIds":["a","b"],"nextCursor":"b"}`, false, 2, "b"},
		"server error is error": {503, `oops`, true, 0, ""},
		"bad json is error":     {200, `{"userIds":`, true, 0, ""},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != "/api/internal/users/u1/followers" || r.URL.Query().Get("size") != "500" {
					t.Errorf("unexpected request %s", r.URL)
				}
				w.WriteHeader(tc.status)
				_, _ = w.Write([]byte(tc.body))
			}))
			defer srv.Close()

			ids, next, err := New("", srv.URL, "", "").FollowersPage(context.Background(), "u1", "", 500)
			if (err != nil) != tc.wantErr {
				t.Fatalf("err = %v, wantErr %v", err, tc.wantErr)
			}
			if len(ids) != tc.wantIDs || next != tc.next {
				t.Fatalf("ids=%v next=%q", ids, next)
			}
		})
	}
}

func TestPostNotFound(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNotFound)
	}))
	defer srv.Close()
	if _, err := New("", "", srv.URL, "").Post(context.Background(), "p1"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("want ErrNotFound, got %v", err)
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
	ids, err := New(srv.URL, "", "", "").Admins(context.Background())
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

	if _, err := New(srv.URL, "", "", "s3cret").Admins(context.Background()); err != nil {
		t.Fatal(err)
	}
	if got != "s3cret" {
		t.Fatalf("X-Internal-Token = %q", got)
	}
}
