package storageadmin

import (
	"context"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"media-service/storage"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/aws/retry"
	"github.com/aws/aws-sdk-go-v2/service/s3"
	"github.com/aws/aws-sdk-go-v2/service/s3/types"
)

type httpBucket struct {
	mu                               sync.Mutex
	objects                          map[string]object
	puts, listAttempts, listFailures int
}

func (b *httpBucket) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	b.mu.Lock()
	defer b.mu.Unlock()
	query := r.URL.Query()
	key := strings.TrimPrefix(r.URL.Path, "/media/")
	switch {
	case r.Method == "HEAD" && r.URL.Path == "/media":
		w.WriteHeader(http.StatusOK)
	case query.Has("versioning"):
		io.WriteString(w, `<VersioningConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/"/>`)
	case query.Has("object-lock"):
		w.WriteHeader(http.StatusNotFound)
		io.WriteString(w, `<Error><Code>ObjectLockConfigurationNotFoundError</Code></Error>`)
	case query.Get("list-type") == "2":
		b.listAttempts++
		if b.listFailures > 0 {
			b.listFailures--
			w.WriteHeader(http.StatusServiceUnavailable)
			io.WriteString(w, `<Error><Code>SlowDown</Code></Error>`)
			return
		}
		var result struct {
			XMLName     xml.Name `xml:"ListBucketResult"`
			IsTruncated bool
			Contents    []struct {
				Key  string
				Size int64
			}
		}
		var names []string
		for key := range b.objects {
			names = append(names, key)
		}
		sort.Strings(names)
		for _, key := range names {
			result.Contents = append(result.Contents, struct {
				Key  string
				Size int64
			}{key, int64(len(b.objects[key].body))})
		}
		xml.NewEncoder(w).Encode(result)
	case r.Method == "GET" && query.Has("tagging"):
		o, ok := b.objects[key]
		if !ok {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		var result struct {
			XMLName xml.Name                      `xml:"Tagging"`
			Tags    []struct{ Key, Value string } `xml:"TagSet>Tag"`
		}
		for _, tag := range o.tags {
			result.Tags = append(result.Tags, struct{ Key, Value string }{aws.ToString(tag.Key), aws.ToString(tag.Value)})
		}
		xml.NewEncoder(w).Encode(result)
	case r.Method == "GET":
		o, ok := b.objects[key]
		if !ok {
			w.WriteHeader(http.StatusNotFound)
			io.WriteString(w, `<Error><Code>NoSuchKey</Code></Error>`)
			return
		}
		for name, value := range map[string]*string{
			"Content-Type": o.info.ContentType, "Cache-Control": o.info.CacheControl,
			"Content-Disposition": o.info.ContentDisposition, "Content-Encoding": o.info.ContentEncoding,
			"Content-Language": o.info.ContentLanguage,
		} {
			if value != nil {
				w.Header().Set(name, *value)
			}
		}
		if o.info.Expires != nil {
			w.Header().Set("Expires", o.info.Expires.UTC().Format(http.TimeFormat))
		}
		for key, value := range o.info.Metadata {
			w.Header().Set("X-Amz-Meta-"+key, value)
		}
		w.Header().Set("ETag", `"same-etag-even-for-different-bodies"`)
		w.Header().Set("Content-Length", strconv.Itoa(len(o.body)))
		io.WriteString(w, o.body)
	case r.Method == "PUT":
		body, err := io.ReadAll(r.Body)
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		o := object{body: string(body), info: s3.GetObjectOutput{
			ContentType: aws.String(r.Header.Get("Content-Type")), CacheControl: aws.String(r.Header.Get("Cache-Control")),
			ContentDisposition: aws.String(r.Header.Get("Content-Disposition")), ContentEncoding: aws.String(r.Header.Get("Content-Encoding")),
			ContentLanguage: aws.String(r.Header.Get("Content-Language")), Metadata: map[string]string{},
		}}
		if value := r.Header.Get("Expires"); value != "" {
			date, err := http.ParseTime(value)
			if err != nil {
				http.Error(w, "bad expires", http.StatusBadRequest)
				return
			}
			o.info.Expires = &date
		}
		for key, values := range r.Header {
			if strings.HasPrefix(strings.ToLower(key), "x-amz-meta-") {
				o.info.Metadata[strings.TrimPrefix(strings.ToLower(key), "x-amz-meta-")] = values[0]
			}
		}
		tags, err := url.ParseQuery(r.Header.Get("X-Amz-Tagging"))
		if err != nil {
			http.Error(w, "bad tags", http.StatusBadRequest)
			return
		}
		for key, values := range tags {
			o.tags = append(o.tags, types.Tag{Key: aws.String(key), Value: aws.String(values[0])})
		}
		b.objects[key] = o
		b.puts++
		w.Header().Set("ETag", `"irrelevant-etag"`)
		w.WriteHeader(http.StatusOK)
	default:
		http.Error(w, "unexpected request", http.StatusBadRequest)
	}
}

func sdkBucket(t *testing.T, endpoint string) Bucket {
	t.Helper()
	client, err := storage.NewClient(storage.ClientConfig{Endpoint: endpoint, Region: "us-east-1", AccessKey: "test-access", SecretKey: "test-secret"})
	if err != nil {
		t.Fatal(err)
	}
	// Keep real SDK retries while removing backoff from local failure-path tests.
	client = s3.New(client.Options(), func(options *s3.Options) {
		options.Retryer = retry.NewStandard(func(options *retry.StandardOptions) {
			options.Backoff = retry.BackoffDelayerFunc(func(int, error) (time.Duration, error) { return 0, nil })
		})
	})
	return Bucket{Client: client, Endpoint: endpoint, Name: "media", Region: "us-east-1"}
}

func TestSDKHTTPStreamingMigrationAndRetry(t *testing.T) {
	rich := obj(strings.Repeat("streamed bytes ", 100000))
	rich.info.CacheControl, rich.info.ContentDisposition = aws.String("max-age=300"), aws.String("inline")
	rich.info.ContentLanguage, rich.info.Expires = aws.String("en"), aws.Time(time.Date(2030, 1, 1, 0, 0, 0, 0, time.UTC))
	rich.info.Metadata = map[string]string{"owner": "test-user"}
	rich.tags = []types.Tag{{Key: aws.String("key &=+"), Value: aws.String("value /&=+")}}
	src := &httpBucket{objects: map[string]object{"folder/a.png": rich, "empty": obj("")}, listFailures: 1}
	dst := &httpBucket{objects: map[string]object{}}
	serverSource, serverTarget := httptest.NewServer(src), httptest.NewServer(dst)
	defer serverSource.Close()
	defer serverTarget.Close()
	s, d := sdkBucket(t, serverSource.URL), sdkBucket(t, serverTarget.URL)
	summary, err := Migrate(context.Background(), s, d, 5*time.Second)
	if err != nil || summary.Copied != 2 || summary.Bytes != int64(len(rich.body)) {
		t.Fatalf("SDK migration: %+v %v", summary, err)
	}
	src.mu.Lock()
	attempts := src.listAttempts
	src.mu.Unlock()
	if attempts != 2 {
		t.Fatalf("SDK did not retry list: %d attempts", attempts)
	}
	summary, err = Migrate(context.Background(), s, d, 5*time.Second)
	if err != nil || summary.Copied != 0 || summary.Skipped != 2 {
		t.Fatalf("SDK resume: %+v %v", summary, err)
	}
	summary, err = Verify(context.Background(), s, d, 5*time.Second)
	if err != nil || summary.Verified != 2 {
		t.Fatalf("SDK verify: %+v %v", summary, err)
	}
	dst.mu.Lock()
	puts := dst.puts
	dst.mu.Unlock()
	if puts != 2 {
		t.Fatalf("unnecessary overwrites: %d", puts)
	}
}

func TestSDKHTTPBodyDeadline(t *testing.T) {
	closed := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Length", "10")
		w.WriteHeader(http.StatusOK)
		w.(http.Flusher).Flush()
		<-r.Context().Done()
		close(closed)
	}))
	defer server.Close()
	bucket := sdkBucket(t, server.URL)
	_, err := read(context.Background(), bucket, "stalled", 50*time.Millisecond)
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("body deadline lost: %v", err)
	}
	select {
	case <-closed:
	case <-time.After(time.Second):
		t.Fatal("timed out GET body was not closed")
	}
}

func TestEmptyKeyAndNilMetadata(t *testing.T) {
	src, dst := fake(t, map[string]object{"": obj("body")}), fake(t, nil)
	s, d := buckets(src, dst)
	summary, err := Migrate(context.Background(), s, d, time.Second)
	if err != nil || summary.Copied != 1 {
		t.Fatalf("empty key: %+v %v", summary, err)
	}
	o := dst.objects[""]
	o.info.Metadata = map[string]string{}
	dst.objects[""] = o
	summary, err = Migrate(context.Background(), s, d, time.Second)
	if err != nil || summary.Skipped != 1 {
		t.Fatal(fmt.Sprintf("nil/empty metadata: %+v %v", summary, err))
	}
}
