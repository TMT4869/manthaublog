package consumer

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"testing"

	"notification-service/client"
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
	followers     []string // sorted ids
	pageSize      int
	failAfterOnce string // fail once when asked for the page after this cursor
	failed        bool
	admins        []string
	adminsErr     error
	post          client.Post
	postErr       error
}

func (l *fakeLookup) FollowersPage(_ context.Context, _ string, after string, _ int) ([]string, string, error) {
	if after != "" && after == l.failAfterOnce && !l.failed {
		l.failed = true
		return nil, "", errors.New("user-service 503")
	}
	start := 0
	if after != "" {
		for i, id := range l.followers {
			if id == after {
				start = i + 1
			}
		}
	}
	end := min(start+l.pageSize, len(l.followers))
	next := ""
	if end < len(l.followers) {
		next = l.followers[end-1]
	}
	return l.followers[start:end], next, nil
}
func (l *fakeLookup) Admins(context.Context) ([]string, error) { return l.admins, l.adminsErr }
func (l *fakeLookup) Post(context.Context, string) (client.Post, error) {
	return l.post, l.postErr
}
func (l *fakeLookup) DisplayName(context.Context, string) (string, error) { return "Alice", nil }

func approvedBody(eventID string) []byte {
	return []byte(fmt.Sprintf(`{"eventId":%q,"eventType":"post.approved","postId":"p1","authorId":"author","title":"Hello","slug":"hello","language":"en"}`, eventID))
}

// ---- item 3 acceptance ----

func TestPostApprovedZeroFollowers(t *testing.T) {
	store := newFakeStore()
	h := NewHandlers(store, &fakePub{}, &fakeLookup{pageSize: 2}, zap.NewNop())
	if err := h.PostApproved(context.Background(), approvedBody("e1")); err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if store.countFor("author", "post_approved") != 1 || len(store.rows) != 1 {
		t.Fatalf("want only the author notification, got %v", store.rows)
	}
}

func TestPostApprovedSecondPageFailsThenRecovers(t *testing.T) {
	followers := []string{"f1", "f2", "f3", "f4", "f5"}
	store := newFakeStore()
	pub := &fakePub{}
	lookup := &fakeLookup{followers: followers, pageSize: 2, failAfterOnce: "f2"}
	h := NewHandlers(store, pub, lookup, zap.NewNop())

	// First delivery: page 1 written, page 2 lookup fails -> error (message must not be acked as done).
	if err := h.PostApproved(context.Background(), approvedBody("e1")); err == nil || isPermanent(err) {
		t.Fatalf("want transient error, got %v", err)
	}
	// Redelivery (same eventId) after recovery.
	if err := h.PostApproved(context.Background(), approvedBody("e1")); err != nil {
		t.Fatalf("retry failed: %v", err)
	}
	for _, f := range followers {
		if got := store.countFor(f, "new_post"); got != 1 {
			t.Errorf("follower %s has %d notifications, want 1", f, got)
		}
	}
	if store.countFor("author", "post_approved") != 1 {
		t.Errorf("author notified %d times", store.countFor("author", "post_approved"))
	}
	if len(pub.sent) != len(followers)+1 {
		t.Errorf("pushed %d realtime messages, want %d (no duplicates)", len(pub.sent), len(followers)+1)
	}
}

func TestPostApprovedStoreFailureIsRetried(t *testing.T) {
	store := newFakeStore()
	store.failOn = 2 // first follower page write fails
	h := NewHandlers(store, &fakePub{}, &fakeLookup{followers: []string{"f1"}, pageSize: 10}, zap.NewNop())
	if err := h.PostApproved(context.Background(), approvedBody("e1")); err == nil {
		t.Fatal("store error must propagate")
	}
	if err := h.PostApproved(context.Background(), approvedBody("e1")); err != nil {
		t.Fatal(err)
	}
	if store.countFor("f1", "new_post") != 1 || store.countFor("author", "post_approved") != 1 {
		t.Fatalf("unexpected rows %v", store.rows)
	}
}

func TestDistinctEventsOfSamePostAreBothDelivered(t *testing.T) {
	store := newFakeStore()
	h := NewHandlers(store, &fakePub{}, &fakeLookup{pageSize: 10}, zap.NewNop())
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

func TestCommentCreatedNotifiesPostAndParentAuthors(t *testing.T) {
	store := newFakeStore()
	lookup := &fakeLookup{post: client.Post{ID: "p1", AuthorID: "author", Title: "T", Slug: "t"}}
	h := NewHandlers(store, &fakePub{}, lookup, zap.NewNop())
	body := []byte(`{"eventId":"c1","commentId":"cm1","postId":"p1","authorId":"bob","parentId":"cm0","parentAuthorId":"carol"}`)
	if err := h.CommentCreated(context.Background(), body); err != nil {
		t.Fatal(err)
	}
	if store.countFor("author", "new_comment") != 1 || store.countFor("carol", "comment_reply") != 1 {
		t.Fatalf("unexpected rows %v", store.rows)
	}
}

func TestCommentOnMissingPostIsAcked(t *testing.T) {
	h := NewHandlers(newFakeStore(), &fakePub{}, &fakeLookup{postErr: client.ErrNotFound}, zap.NewNop())
	if err := h.CommentCreated(context.Background(), []byte(`{"eventId":"c1","postId":"p1","authorId":"bob"}`)); err != nil {
		t.Fatalf("want nil, got %v", err)
	}
}
