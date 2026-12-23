package consumer

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"image"
	"image/png"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"

	"media-service/handler"
	"media-service/mq"
	"media-service/processor"
	"media-service/publisher"
	"media-service/router"
	"media-service/storage"

	amqp "github.com/rabbitmq/amqp091-go"
	"go.uber.org/zap"
)

type ackRecord struct {
	acks, nacks int
	requeue     bool
}

func (a *ackRecord) Ack(uint64, bool) error { a.acks++; return nil }
func (a *ackRecord) Nack(_ uint64, _ bool, requeue bool) error {
	a.nacks++
	a.requeue = requeue
	return nil
}
func (a *ackRecord) Reject(_ uint64, requeue bool) error { return a.Nack(0, false, requeue) }

type published struct {
	exchange, key string
	msg           amqp.Publishing
}

type fakePub struct{ out []published }

func (p *fakePub) Publish(_ context.Context, exchange, key string, msg amqp.Publishing) error {
	p.out = append(p.out, published{exchange, key, msg})
	return nil
}

func newTestConsumer(proc Processor) (*Consumer, *fakePub) {
	pub := &fakePub{}
	return &Consumer{processor: proc, settler: mq.NewSettler(pub, 3, zap.NewNop()), logger: zap.NewNop()}, pub
}

func delivery(t *testing.T, ack *ackRecord, userID, filename string, headers amqp.Table) amqp.Delivery {
	t.Helper()
	body, err := json.Marshal(publisher.MediaProcessEvent{UserID: userID, Filename: filename})
	if err != nil {
		t.Fatal(err)
	}
	return amqp.Delivery{Acknowledger: ack, Body: body, Headers: headers, ContentType: "application/json"}
}

type procFunc func(userID, filename string) error

func (f procFunc) Process(userID, filename string) error { return f(userID, filename) }

func TestHandleOutcomes(t *testing.T) {
	transient := errors.New("storage timeout")
	cases := []struct {
		name    string
		err     error
		headers amqp.Table
		wantKey string // "" = nothing published
	}{
		{name: "success"},
		{name: "original deleted", err: processor.ErrSourceGone},
		{name: "undecodable goes to DLQ", err: processor.ErrUndecodable, wantKey: "dlx.exchange/media.process"},
		{name: "transient failure is delayed", err: transient, wantKey: "/media.process.retry"},
		{name: "retries used up", err: transient, headers: amqp.Table{mq.HeaderRetryCount: int64(3)}, wantKey: "dlx.exchange/media.process"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			c, pub := newTestConsumer(procFunc(func(string, string) error { return tc.err }))
			ack := &ackRecord{}
			c.handle(delivery(t, ack, "u", "a.png", tc.headers))
			if ack.acks != 1 || ack.nacks != 0 {
				t.Fatalf("want exactly one ack: %+v", ack)
			}
			got := ""
			if len(pub.out) == 1 {
				got = pub.out[0].exchange + "/" + pub.out[0].key
			}
			if got != tc.wantKey || len(pub.out) > 1 {
				t.Fatalf("published %+v, want %q", pub.out, tc.wantKey)
			}
		})
	}
}

func TestHandleInvalidEventGoesToDLQ(t *testing.T) {
	for _, body := range []string{"not json", `{"userId":"u"}`} {
		c, pub := newTestConsumer(procFunc(func(string, string) error { t.Fatal("processed invalid event"); return nil }))
		ack := &ackRecord{}
		c.handle(amqp.Delivery{Acknowledger: ack, Body: []byte(body)})
		if ack.acks != 1 || len(pub.out) != 1 || pub.out[0].exchange != "dlx.exchange" {
			t.Fatalf("%q: %+v %+v", body, ack, pub.out)
		}
	}
}

// End-to-end worker tests against local storage, the real processor and the
// real delete API.

const (
	user = "u"
	file = "44444444-4444-4444-4444-444444444444.png"
)

// hookStore runs a hook once, when the matching operation is reached.
type hookStore struct {
	storage.Storage
	afterGet   func()
	beforeSave map[string]func()
}

func (h *hookStore) Get(userID, filename string) (io.ReadCloser, error) {
	rc, err := h.Storage.Get(userID, filename)
	if err == nil && h.afterGet != nil {
		// Read the original fully first so the job really holds it.
		data, rerr := io.ReadAll(rc)
		_ = rc.Close()
		if rerr != nil {
			return nil, rerr
		}
		hook := h.afterGet
		h.afterGet = nil
		hook()
		return io.NopCloser(bytes.NewReader(data)), nil
	}
	return rc, err
}

func (h *hookStore) Save(src io.Reader, userID, filename string, size int64) error {
	if hook := h.beforeSave[filename]; hook != nil {
		delete(h.beforeSave, filename)
		hook()
	}
	return h.Storage.Save(src, userID, filename, size)
}

type nopPublisher struct{}

func (nopPublisher) PublishMediaProcess(publisher.MediaProcessEvent) error { return nil }

func setup(t *testing.T) (*storage.LocalStorage, http.Handler) {
	t.Helper()
	root := t.TempDir()
	local := storage.NewLocal(root)
	var content bytes.Buffer
	_ = png.Encode(&content, image.NewRGBA(image.Rect(0, 0, 16, 16)))
	if err := local.Save(bytes.NewReader(content.Bytes()), user, file, int64(content.Len())); err != nil {
		t.Fatal(err)
	}
	return local, router.Setup(handler.New(local, nopPublisher{}, zap.NewNop()), root)
}

func apiDelete(t *testing.T, r http.Handler) {
	t.Helper()
	req := httptest.NewRequest(http.MethodDelete, "/api/media/"+file, nil)
	req.Header.Set("X-User-ID", user)
	req.Header.Set("X-User-Role", "AUTHOR")
	w := httptest.NewRecorder()
	r.ServeHTTP(w, req)
	if w.Code != 200 {
		t.Fatalf("delete: %d %s", w.Code, w.Body.String())
	}
}

func assertAllAbsent(t *testing.T, s storage.Storage) {
	t.Helper()
	names := []string{file}
	for _, v := range processor.VariantNames() {
		names = append(names, processor.VariantFilename(v, file))
	}
	for _, name := range names {
		if ok, err := s.Exists(user, name); ok || err != nil {
			t.Fatalf("%s present after delete (err=%v)", name, err)
		}
	}
}

func runDeletedJob(t *testing.T, s storage.Storage) {
	t.Helper()
	c, out := newTestConsumer(processor.New(s))
	ack := &ackRecord{}
	c.handle(delivery(t, ack, user, file, nil))
	if ack.acks != 1 || ack.nacks != 0 || len(out.out) != 0 {
		t.Fatalf("job for deleted media must be acked without retry: ack=%+v republished=%d", ack, len(out.out))
	}
}

func TestJobPendingWhenDeleteArrives(t *testing.T) {
	local, r := setup(t)
	apiDelete(t, r)
	runDeletedJob(t, local)
	assertAllAbsent(t, local)
}

func TestJobThatReadOriginalWhenDeleteArrives(t *testing.T) {
	t.Run("delete after original read", func(t *testing.T) {
		local, r := setup(t)
		store := &hookStore{Storage: local}
		store.afterGet = func() { apiDelete(t, r) }
		runDeletedJob(t, store)
		assertAllAbsent(t, local)
	})
	// The worst case: the job has checked that the original exists and is
	// about to write a variant when the whole delete runs. Covers the check
	// before the next variant and the final check after the last variant.
	for _, v := range processor.VariantNames() {
		t.Run("delete just before writing "+v, func(t *testing.T) {
			local, r := setup(t)
			store := &hookStore{Storage: local, beforeSave: map[string]func(){
				processor.VariantFilename(v, file): func() { apiDelete(t, r) },
			}}
			runDeletedJob(t, store)
			assertAllAbsent(t, local)
		})
	}
}

func TestJobWithoutDeleteWritesVariants(t *testing.T) {
	local, _ := setup(t)
	c, _ := newTestConsumer(processor.New(local))
	ack := &ackRecord{}
	c.handle(delivery(t, ack, user, file, nil))
	if ack.acks != 1 {
		t.Fatalf("%+v", ack)
	}
	for _, v := range processor.VariantNames() {
		if ok, err := local.Exists(user, processor.VariantFilename(v, file)); !ok || err != nil {
			t.Fatalf("%s missing (err=%v)", v, err)
		}
	}
}
