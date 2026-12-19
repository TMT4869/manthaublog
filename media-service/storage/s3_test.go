package storage

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func testConfig(endpoint string) S3Config {
	return S3Config{ClientConfig: ClientConfig{Endpoint: endpoint, Region: "us-east-1", AccessKey: "test", SecretKey: "synthetic-test-secret"}, Bucket: "media", PublicBaseURL: "http://localhost:9000/media/", Timeout: time.Second}
}

func TestS3Validation(t *testing.T) {
	for _, raw := range []string{"", "rustfs:9000", "ftp://localhost", "http://user:pass@localhost", "http://localhost?secret=x", "http://localhost?", "http://localhost/#x"} {
		if _, err := NewClient(ClientConfig{Endpoint: raw, Region: "us-east-1", AccessKey: "a", SecretKey: "b"}); err == nil {
			t.Errorf("accepted endpoint %q", raw)
		}
	}
	for _, field := range []string{"region", "access", "secret", "path"} {
		cfg := testConfig("http://localhost").ClientConfig
		switch field {
		case "region":
			cfg.Region = ""
		case "access":
			cfg.AccessKey = ""
		case "secret":
			cfg.SecretKey = ""
		case "path":
			cfg.Endpoint += "/bucket"
		}
		if _, err := NewClient(cfg); err == nil {
			t.Errorf("accepted invalid %s", field)
		}
	}
	for _, field := range []string{"bucket", "publicURL", "timeout"} {
		cfg := testConfig("http://localhost")
		switch field {
		case "bucket":
			cfg.Bucket = ""
		case "publicURL":
			cfg.PublicBaseURL = "/media"
		case "timeout":
			cfg.Timeout = 0
		}
		if err := cfg.Validate(); err == nil {
			t.Errorf("accepted invalid %s", field)
		}
	}
}

func TestS3PublicURL(t *testing.T) {
	s := &S3Storage{publicBaseURL: "http://localhost:9000/media"}
	if got := s.PublicURL("user 1", "a #?.png", "original"); got != "http://localhost:9000/media/user%201/a%20%23%3F.png" {
		t.Fatal(got)
	}
	for _, variant := range []string{"thumbnail", "medium", "large"} {
		if got := s.PublicURL("u", "file.png", variant); got != "http://localhost:9000/media/u/"+variant+"_file.jpg" {
			t.Fatal(got)
		}
	}
}

// A real SDK client against a local HTTP server also catches non-seekable PUT signing bugs.
func TestS3Operations(t *testing.T) {
	var methods []string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		methods = append(methods, r.Method)
		if r.Header.Get("Authorization") == "" {
			t.Error("missing request signature")
		}
		if r.Method == http.MethodHead {
			if r.URL.Path != "/media" {
				t.Error(r.URL.Path)
			}
			return
		}
		if r.URL.Path != "/media/u/photo.png" {
			t.Error(r.URL.Path)
		}
		switch r.Method {
		case http.MethodPut:
			body, _ := io.ReadAll(r.Body)
			if string(body) != "image-data" || r.Header.Get("Content-Type") != "image/png" {
				t.Errorf("body=%q type=%s", body, r.Header.Get("Content-Type"))
			}
		case http.MethodGet:
			_, _ = w.Write([]byte("image-data"))
		case http.MethodDelete:
			w.WriteHeader(http.StatusNoContent)
		default:
			t.Error("unexpected mutation", r.Method)
		}
	}))
	defer server.Close()
	s, err := NewS3(testConfig(server.URL))
	if err != nil {
		t.Fatal(err)
	}
	if len(methods) != 1 || methods[0] != "HEAD" {
		t.Fatal("constructor must only check bucket", methods)
	}
	if err := s.Save(struct{ io.Reader }{strings.NewReader("image-data")}, "u", "photo.png", 10); err != nil {
		t.Fatal(err)
	}
	body, err := s.Get("u", "photo.png")
	if err != nil {
		t.Fatal(err)
	}
	data, err := io.ReadAll(body)
	_ = body.Close()
	if err != nil || string(data) != "image-data" {
		t.Fatalf("read=%q err=%v", data, err)
	}
	if err := s.Delete("u", "photo.png"); err != nil {
		t.Fatal(err)
	}
}

func TestS3MIMETypes(t *testing.T) {
	for filename, want := range map[string]string{"a.jpg": "image/jpeg", "a.JPEG": "image/jpeg", "a.png": "image/png", "a.webp": "image/webp", "a.gif": "image/gif", "a.txt": "application/octet-stream", "thumbnail_a.jpg": "image/jpeg"} {
		if got := contentType(filename); got != want {
			t.Errorf("%s: %s", filename, got)
		}
	}
}

func TestS3Errors(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusForbidden)
		_, _ = io.WriteString(w, "<Error><Code>AccessDenied</Code><Message>denied</Message></Error>")
	}))
	defer server.Close()
	if _, err := NewS3(testConfig(server.URL)); err == nil {
		t.Fatal("accepted denied bucket")
	}
	client, _ := NewClient(testConfig(server.URL).ClientConfig)
	s := &S3Storage{client: client, bucket: "media", timeout: time.Second}
	if err := s.Save(bytes.NewReader(nil), "u", "a.png", 0); err == nil {
		t.Fatal("PUT error hidden")
	}
	if _, err := s.Get("u", "a.png"); err == nil {
		t.Fatal("GET error hidden")
	}
	if err := s.Delete("u", "a.png"); err == nil {
		t.Fatal("DELETE error hidden")
	}
	if ok, err := s.Exists("u", "a.png"); err == nil || ok {
		t.Fatal("HEAD error hidden")
	}
}

func TestS3GetDeadlineCoversBody(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodHead {
			return
		}
		w.Header().Set("Content-Length", "10")
		w.WriteHeader(http.StatusOK)
		w.(http.Flusher).Flush()
		<-r.Context().Done()
	}))
	defer server.Close()
	cfg := testConfig(server.URL)
	cfg.Timeout = 150 * time.Millisecond
	s, err := NewS3(cfg)
	if err != nil {
		t.Fatal(err)
	}
	body, err := s.Get("u", "a.png")
	if err != nil {
		t.Fatal(err)
	}
	if body.(*cancelReadCloser).cancel == nil {
		t.Fatal("missing cancel")
	}
	start := time.Now()
	_, err = io.ReadAll(body)
	_ = body.Close()
	if err == nil || time.Since(start) > time.Second {
		t.Fatalf("deadline not applied: %v", err)
	}
}

func TestCancelReadCloser(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	r := &cancelReadCloser{ReadCloser: io.NopCloser(strings.NewReader("body")), cancel: cancel}
	if ctx.Err() != nil {
		t.Fatal("canceled too soon")
	}
	if _, err := io.ReadAll(r); err != nil {
		t.Fatal(err)
	}
	if ctx.Err() == nil {
		t.Fatal("EOF did not cancel")
	}
	_ = r.Close()
}

func TestS3NotFoundIsDistinct(t *testing.T) {
	var mode string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/xml")
		switch mode {
		case "missing-key":
			w.WriteHeader(http.StatusNotFound)
			if r.Method != http.MethodHead {
				_, _ = io.WriteString(w, "<Error><Code>NoSuchKey</Code><Message>gone</Message></Error>")
			}
		case "missing-bucket":
			w.WriteHeader(http.StatusNotFound)
			if r.Method != http.MethodHead {
				_, _ = io.WriteString(w, "<Error><Code>NoSuchBucket</Code><Message>no bucket</Message></Error>")
			}
		case "delete-absent":
			w.WriteHeader(http.StatusNoContent)
		default:
			// Not retried by the SDK, so the test stays fast.
			w.WriteHeader(http.StatusForbidden)
			if r.Method != http.MethodHead {
				_, _ = io.WriteString(w, "<Error><Code>AccessDenied</Code><Message>denied</Message></Error>")
			}
		}
	}))
	defer server.Close()
	client, _ := NewClient(testConfig(server.URL).ClientConfig)
	s := &S3Storage{client: client, bucket: "media", timeout: 5 * time.Second}

	mode = "missing-key"
	if _, err := s.Get("u", "a.png"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("GET NoSuchKey: %v", err)
	}
	if ok, err := s.Exists("u", "a.png"); ok || err != nil {
		t.Fatalf("HEAD 404: %v %v", ok, err)
	}
	if err := s.Delete("u", "a.png"); err != nil {
		t.Fatalf("DELETE NoSuchKey must be idempotent: %v", err)
	}

	mode = "delete-absent"
	for i := 0; i < 2; i++ {
		if err := s.Delete("u", "a.png"); err != nil {
			t.Fatalf("repeat DELETE: %v", err)
		}
	}

	mode = "missing-bucket"
	if _, err := s.Get("u", "a.png"); err == nil || errors.Is(err, ErrNotFound) {
		t.Fatalf("NoSuchBucket is a real error: %v", err)
	}
	if err := s.Delete("u", "a.png"); err == nil {
		t.Fatal("NoSuchBucket DELETE hidden")
	}

	mode = "broken"
	if _, err := s.Get("u", "a.png"); err == nil || errors.Is(err, ErrNotFound) {
		t.Fatalf("GET 403: %v", err)
	}
	if ok, err := s.Exists("u", "a.png"); err == nil || ok {
		t.Fatalf("HEAD 403: %v %v", ok, err)
	}
	if err := s.Delete("u", "a.png"); err == nil {
		t.Fatal("DELETE 403 hidden")
	}
}
