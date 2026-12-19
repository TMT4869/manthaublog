package consumer

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sync"

	"notification-service/client"
	"notification-service/db"
	"notification-service/publisher"

	"go.uber.org/zap"
)

const (
	followerPageSize = 500
	workerPool       = 8
)

// Lookup is the subset of client.Client the handlers need (faked in tests).
type Lookup interface {
	FollowersPage(ctx context.Context, authorID, after string, size int) ([]string, string, error)
	Admins(ctx context.Context) ([]string, error)
	Post(ctx context.Context, postID string) (client.Post, error)
	DisplayName(ctx context.Context, userID string) (string, error)
}

// permanentError marks a message that can never succeed (bad payload); it is dead-lettered, not retried.
type permanentError struct{ err error }

func (e permanentError) Error() string { return e.err.Error() }
func (e permanentError) Unwrap() error { return e.err }

func permanent(err error) error { return permanentError{err} }

func isPermanent(err error) bool {
	var p permanentError
	return errors.As(err, &p)
}

// Handlers turns events into stored notifications. Every handler returns an error when any
// recipient lookup or store write fails, so the message is retried; the store's
// (eventId, userId, type) uniqueness makes the retry skip recipients already written.
type Handlers struct {
	store  db.Storer
	pub    publisher.Publisher
	lookup Lookup
	logger *zap.Logger
}

func NewHandlers(store db.Storer, pub publisher.Publisher, lookup Lookup, logger *zap.Logger) *Handlers {
	return &Handlers{store: store, pub: pub, lookup: lookup, logger: logger}
}

func decode(body []byte, v any) error {
	if err := json.Unmarshal(body, v); err != nil {
		return permanent(fmt.Errorf("decode: %w", err))
	}
	return nil
}

// save stores notifications idempotently and pushes only the newly created ones to Redis.
func (h *Handlers) save(ctx context.Context, ns []db.Notification) error {
	if len(ns) == 0 {
		return nil
	}
	inserted, err := h.store.Insert(ctx, ns)
	if err != nil {
		return fmt.Errorf("store notifications: %w", err)
	}
	h.fanOut(ctx, inserted)
	return nil
}

// fanOut pushes notifications to Redis Pub/Sub with a fixed worker pool. Best effort: the
// notification is already persisted and shows up in the list API even if the push fails.
func (h *Handlers) fanOut(ctx context.Context, ns []db.Notification) {
	jobs := make(chan db.Notification)
	var wg sync.WaitGroup
	for i := 0; i < min(workerPool, len(ns)); i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for n := range jobs {
				if err := h.pub.Publish(ctx, n.UserID, n.ToJSON()); err != nil {
					h.logger.Warn("redis publish failed", zap.String("userID", n.UserID), zap.Error(err))
				}
			}
		}()
	}
	for _, n := range ns {
		jobs <- n
	}
	close(jobs)
	wg.Wait()
}

func (h *Handlers) PostApproved(ctx context.Context, body []byte) error {
	var e PostEvent
	if err := decode(body, &e); err != nil {
		return err
	}
	if e.PostID == "" || e.AuthorID == "" {
		return permanent(errors.New("post.approved: missing postId/authorId"))
	}
	key := eventKey(e.EventID, "post.approved", e.PostID)
	link := postLink(e.Slug)

	if err := h.save(ctx, []db.Notification{{
		EventID: key, UserID: e.AuthorID, Type: "post_approved",
		Title: fmt.Sprintf("Your post \"%s\" has been approved", e.Title), Link: link,
	}}); err != nil {
		return err
	}

	// Page through followers. Any failed page aborts with an error; the retry walks all pages
	// again and the unique index drops the recipients that were already written.
	after := ""
	for {
		ids, next, err := h.lookup.FollowersPage(ctx, e.AuthorID, after, followerPageSize)
		if err != nil {
			return err
		}
		batch := make([]db.Notification, 0, len(ids))
		for _, id := range ids {
			if id == e.AuthorID {
				continue
			}
			batch = append(batch, db.Notification{
				EventID: key, UserID: id, Type: "new_post",
				Title: fmt.Sprintf("New post: \"%s\"", e.Title), Link: link,
			})
		}
		if err := h.save(ctx, batch); err != nil {
			return err
		}
		if next == "" {
			return nil
		}
		after = next
	}
}

func (h *Handlers) PostSubmitted(ctx context.Context, body []byte) error {
	var e PostEvent
	if err := decode(body, &e); err != nil {
		return err
	}
	if e.PostID == "" {
		return permanent(errors.New("post.submitted: missing postId"))
	}
	admins, err := h.lookup.Admins(ctx)
	if err != nil {
		return err
	}
	key := eventKey(e.EventID, "post.submitted", e.PostID)
	ns := make([]db.Notification, 0, len(admins))
	for _, id := range admins {
		ns = append(ns, db.Notification{
			EventID: key, UserID: id, Type: "post_submitted",
			Title: fmt.Sprintf("New post submitted: \"%s\"", e.Title),
			Link:  "/admin/posts/" + e.PostID,
		})
	}
	return h.save(ctx, ns)
}

func (h *Handlers) PostRejected(ctx context.Context, body []byte) error {
	var e PostEvent
	if err := decode(body, &e); err != nil {
		return err
	}
	if e.PostID == "" || e.AuthorID == "" {
		return permanent(errors.New("post.rejected: missing postId/authorId"))
	}
	return h.save(ctx, []db.Notification{{
		EventID: eventKey(e.EventID, "post.rejected", e.PostID),
		UserID:  e.AuthorID, Type: "post_rejected",
		Title: fmt.Sprintf("Your post \"%s\" was rejected", e.Title),
		Body:  e.Reason,
	}})
}

func (h *Handlers) UserFollowed(ctx context.Context, body []byte) error {
	var e UserFollowedEvent
	if err := decode(body, &e); err != nil {
		return err
	}
	if e.FollowerID == "" || e.FollowingID == "" {
		return permanent(errors.New("user.followed: missing followerId/followingId"))
	}
	name := e.FollowerUsername
	if name == "" {
		name = "Someone"
	}
	return h.save(ctx, []db.Notification{{
		EventID: eventKey(e.EventID, "user.followed", e.FollowerID+">"+e.FollowingID),
		UserID:  e.FollowingID, Type: "new_follower",
		Title: fmt.Sprintf("%s started following you", name),
	}})
}

func (h *Handlers) CommentCreated(ctx context.Context, body []byte) error {
	var e CommentCreatedEvent
	if err := decode(body, &e); err != nil {
		return err
	}
	if e.PostID == "" || e.AuthorID == "" {
		return permanent(errors.New("comment.created: missing postId/authorId"))
	}

	post, err := h.lookup.Post(ctx, e.PostID)
	if errors.Is(err, client.ErrNotFound) {
		h.logger.Info("comment on missing/unpublished post, no notification", zap.String("postId", e.PostID))
		return nil
	}
	if err != nil {
		return err
	}
	name, err := h.lookup.DisplayName(ctx, e.AuthorID)
	if errors.Is(err, client.ErrNotFound) {
		name = "Someone"
	} else if err != nil {
		return err
	}

	key := eventKey(e.EventID, "comment.created", e.CommentID)
	link := postLink(post.Slug)
	var ns []db.Notification
	if post.AuthorID != "" && post.AuthorID != e.AuthorID {
		ns = append(ns, db.Notification{
			EventID: key, UserID: post.AuthorID, Type: "new_comment",
			Title: fmt.Sprintf("%s commented on your post \"%s\"", name, post.Title), Link: link,
		})
	}
	if e.ParentAuthorID != "" && e.ParentAuthorID != e.AuthorID && e.ParentAuthorID != post.AuthorID {
		ns = append(ns, db.Notification{
			EventID: key, UserID: e.ParentAuthorID, Type: "comment_reply",
			Title: fmt.Sprintf("%s replied to your comment on \"%s\"", name, post.Title), Link: link,
		})
	}
	return h.save(ctx, ns)
}
