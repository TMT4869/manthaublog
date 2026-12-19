package integration_test

import (
	"bytes"
	"context"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"media-service/storage"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/google/uuid"
)

// Explicit opt-in: the supplied server must be disposable and credentials administrative.
func TestRustFSSyntheticMigration(t *testing.T) {
	endpoint := os.Getenv("RUSTFS_TEST_ENDPOINT")
	if endpoint == "" {
		t.Skip("set RUSTFS_TEST_* for a disposable RustFS server")
	}
	cfg := storage.ClientConfig{Endpoint: endpoint, Region: "us-east-1", AccessKey: os.Getenv("RUSTFS_TEST_ACCESS_KEY"), SecretKey: os.Getenv("RUSTFS_TEST_SECRET_KEY")}
	client, err := storage.NewClient(cfg)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	defer cancel()
	binary := filepath.Join(t.TempDir(), "storage-admin")
	if runtime.GOOS == "windows" {
		binary += ".exe"
	}
	build := exec.CommandContext(ctx, "go", "build", "-o", binary, "./cmd/storage-admin")
	build.Dir = ".."
	if out, err := build.CombinedOutput(); err != nil {
		t.Fatalf("build: %s %v", out, err)
	}
	source := "migration-source-" + uuid.NewString()
	target := "migration-target-" + uuid.NewString()
	env := []string{}
	for _, e := range os.Environ() {
		if !strings.HasPrefix(e, "S3_") && !strings.HasPrefix(e, "SOURCE_S3_") {
			env = append(env, e)
		}
	}
	common := append(env, "S3_ENDPOINT="+cfg.Endpoint, "S3_REGION="+cfg.Region, "S3_ACCESS_KEY="+cfg.AccessKey, "S3_SECRET_KEY="+cfg.SecretKey, "SOURCE_S3_ENDPOINT="+cfg.Endpoint, "SOURCE_S3_REGION="+cfg.Region, "SOURCE_S3_ACCESS_KEY="+cfg.AccessKey, "SOURCE_S3_SECRET_KEY="+cfg.SecretKey, "SOURCE_S3_BUCKET="+source)
	run := func(bucket, command string, wantSuccess bool) {
		t.Helper()
		cmd := exec.CommandContext(ctx, binary, command)
		cmd.Env = append(append([]string{}, common...), "S3_BUCKET="+bucket)
		out, err := cmd.CombinedOutput()
		if (err == nil) != wantSuccess {
			t.Fatalf("%s: %s %v", command, out, err)
		}
	}
	for _, bucket := range []string{source, target} {
		bucket := bucket
		t.Cleanup(func() {
			cleanupCtx, done := context.WithTimeout(context.Background(), 30*time.Second)
			defer done()
			pager := s3.NewListObjectsV2Paginator(client, &s3.ListObjectsV2Input{Bucket: aws.String(bucket)})
			for pager.HasMorePages() {
				page, err := pager.NextPage(cleanupCtx)
				if err != nil {
					t.Errorf("cleanup list %s: %v", bucket, err)
					return
				}
				for _, obj := range page.Contents {
					if _, err := client.DeleteObject(cleanupCtx, &s3.DeleteObjectInput{Bucket: aws.String(bucket), Key: obj.Key}); err != nil {
						t.Error(err)
					}
				}
			}
			if _, err := client.DeleteBucket(cleanupCtx, &s3.DeleteBucketInput{Bucket: aws.String(bucket)}); err != nil {
				t.Error(err)
			}
		})
		run(bucket, "init", true)
		run(bucket, "init", true)
	}
	newStore := func(bucket string) *storage.S3Storage {
		s, err := storage.NewS3(storage.S3Config{ClientConfig: cfg, Bucket: bucket, PublicBaseURL: strings.TrimRight(endpoint, "/") + "/" + bucket, Timeout: 30 * time.Second})
		if err != nil {
			t.Fatal(err)
		}
		return s
	}
	src, dst := newStore(source), newStore(target)
	data := []byte("synthetic image contents")
	httpClient := &http.Client{Timeout: 30 * time.Second}
	if err := src.Save(bytes.NewReader(data), "test-user", "image.png", int64(len(data))); err != nil {
		t.Fatal(err)
	}
	for _, method := range []string{http.MethodGet, http.MethodPut, http.MethodDelete} {
		req, _ := http.NewRequestWithContext(ctx, method, src.PublicURL("test-user", "image.png", "original"), bytes.NewReader(data))
		resp, err := httpClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(resp.Body)
		_ = resp.Body.Close()
		if method == http.MethodGet {
			if resp.StatusCode != 200 || !bytes.Equal(body, data) || resp.Header.Get("Content-Type") != "image/png" {
				t.Fatalf("public GET: %d %q", resp.StatusCode, body)
			}
		} else if resp.StatusCode < 400 {
			t.Fatalf("anonymous %s allowed", method)
		}
	}
	listRequest, _ := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimRight(endpoint, "/")+"/"+source+"?list-type=2", nil)
	resp, err := httpClient.Do(listRequest)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode < 400 {
		t.Fatal("anonymous listing allowed")
	}
	run(target, "migrate", true)
	run(target, "verify", true)
	run(target, "migrate", true)
	if err := dst.Save(bytes.NewReader(bytes.Repeat([]byte("x"), len(data))), "test-user", "image.png", int64(len(data))); err != nil {
		t.Fatal(err)
	}
	run(target, "verify", false)
	run(target, "migrate", true)
	run(target, "verify", true)
	if err := dst.Save(bytes.NewReader(data), "test-user", "extra.png", int64(len(data))); err != nil {
		t.Fatal(err)
	}
	run(target, "verify", false)
	if err := dst.Delete("test-user", "extra.png"); err != nil {
		t.Fatal(err)
	}
	run(target, "verify", true)
	if err := dst.Delete("test-user", "image.png"); err != nil {
		t.Fatal(err)
	}
	if rc, err := dst.Get("test-user", "image.png"); err == nil {
		_ = rc.Close()
		t.Fatal("deleted object still readable")
	}
}
