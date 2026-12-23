package consumer

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"testing"

	"notification-service/db"

	"go.uber.org/zap"
)

// ---- fakes ----

// fakeStore mimics the Mongo unique index on (event_id, user_id, type).
type fakeStore struct {
	mu     sync.Mutex
	rows   map[string]db.Notification
	failOn int // fail the Nth Insert call (1-based), 0 = never
	calls  int
}

func newFakeStore() *fakeStore { return &fakeStore{rows: map[string]db.Notification{}} }

func (s *fakeStore) Insert(_ context.Context, ns []db.Notification) ([]db.Notification, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.calls++
	if s.failOn == s.calls {
		return nil, errors.New("mongo down")
	}
	var inserted []db.Notification
	for _, n := range ns {
		k := n.EventID + "|" + n.UserID + "|" + n.Type
		if _, ok := s.rows[k]; ok {
			continue
		}
		s.rows[k] = n
		inserted = append(inserted, n)
	}
	return inserted, nil
}
func (s *fakeStore) List(context.Context, string, int, int) ([]db.Notification, error) {
	return nil, nil
}
func (s *fakeStore) MarkRead(context.Context, string, string) error { return nil }
func (s *fakeStore) MarkAllRead(context.Context, string) error      { return nil }

func (s *fakeStore) countFor(userID, typ string) int {
	n := 0
	for _, r := range s.rows {
		if r.UserID == userID && r.Type == typ {
			n++
		}
	}
	return n
}

type fakePub struct {
	mu   sync.Mutex
	sent []string
}

func (p *fakePub) Publish(_ context.Context, userID, _ string) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.sent = append(p.sent, userID)
	return nil
}

type fakeLookup struct {
	admins    []string
	adminsErr error
}

func (l *fakeLookup) Admins(context.Context) ([]string, error) { return l.admins, l.adminsErr }

func approvedBody(eventID string) []byte {
	return []byte(fmt.Sprintf(`{"eventId":%q,"eventType":"post.approved","postId":"p1","authorId":"author","title":"Hello","slug":"hello","language":"en"}`, eventID))
}

func TestPostApprovedNotifiesOnlyTheAuthorOnce(t *testing.T) {
	store, pub := newFakeStore(), &fakePub{}
	h := NewHandlers(store, pub, &fakeLookup{admins: []string{"a1"}}, zap.NewNop())
	for range 2 { // the second is a redelivery
		if err := h.PostApproved(context.Background(), approvedBody("e1")); err != nil {
			t.Fatal(err)
		}
	}
	if store.countFor("author", "post_approved") != 1 || len(store.rows) != 1 || len(pub.sent) != 1 {
		t.Fatalf("rows %v, pushed to %v", store.rows, pub.sent)
	}
}

func TestStoreFailureIsRetried(t *testing.T) {
	store := newFakeStore()
	store.failOn = 1
	h := NewHandlers(store, &fakePub{}, &fakeLookup{}, zap.NewNop())
	if err := h.PostApproved(context.Background(), approvedBody("e1")); err == nil || isPermanent(err) {
		t.Fatalf("want transient error, got %v", err)
	}
	if err := h.PostApproved(context.Background(), approvedBody("e1")); err != nil {
		t.Fatal(err)
	}
	if store.countFor("author", "post_approved") != 1 {
		t.Fatalf("unexpected rows %v", store.rows)
	}
}

func TestDistinctEventsOfSamePostAreBothDelivered(t *testing.T) {
	store := newFakeStore()
	h := NewHandlers(store, &fakePub{}, &fakeLookup{}, zap.NewNop())
	_ = h.PostApproved(context.Background(), approvedBody("e1"))
	_ = h.PostApproved(context.Background(), approvedBody("e2")) // e.g. re-approved after archive
	if got := store.countFor("author", "post_approved"); got != 2 {
		t.Fatalf("want 2 notifications for 2 distinct events, got %d", got)
	}
}

func TestPostSubmittedNotifiesAdmins(t *testing.T) {
	store := newFakeStore()
	h := NewHandlers(store, &fakePub{}, &fakeLookup{admins: []string{"a1", "a2"}}, zap.NewNop())
	body := []byte(`{"eventId":"s1","postId":"p1","authorId":"author","title":"T","slug":"t"}`)
	if err := h.PostSubmitted(context.Background(), body); err != nil {
		t.Fatal(err)
	}
	if store.countFor("a1", "post_submitted") != 1 || store.countFor("a2", "post_submitted") != 1 {
		t.Fatalf("admins not notified: %v", store.rows)
	}
}

func TestPostSubmittedAdminLookupFailureIsTransient(t *testing.T) {
	h := NewHandlers(newFakeStore(), &fakePub{}, &fakeLookup{adminsErr: errors.New("auth down")}, zap.NewNop())
	err := h.PostSubmitted(context.Background(), []byte(`{"eventId":"s1","postId":"p1"}`))
	if err == nil || isPermanent(err) {
		t.Fatalf("want transient error, got %v", err)
	}
}

func TestBadPayloadIsPermanent(t *testing.T) {
	h := NewHandlers(newFakeStore(), &fakePub{}, &fakeLookup{}, zap.NewNop())
	if err := h.PostApproved(context.Background(), []byte(`not json`)); !isPermanent(err) {
		t.Fatalf("want permanent, got %v", err)
	}
}
