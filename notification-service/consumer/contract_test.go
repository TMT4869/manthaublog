package consumer

import (
	"encoding/json"
	"os"
	"testing"
)

// Samples shared with the Java producers, see contracts/README.md.
func decodeSample(t *testing.T, event string, v any) {
	t.Helper()
	raw, err := os.ReadFile("../../contracts/events/" + event + ".json")
	if err != nil {
		t.Skip("repository root not available")
	}
	if err := json.Unmarshal(raw, v); err != nil {
		t.Fatalf("%s: %v", event, err)
	}
}

func TestConsumedEventsMatchContract(t *testing.T) {
	for _, event := range []string{"post.submitted", "post.approved", "post.rejected"} {
		var e PostEvent
		decodeSample(t, event, &e)
		if e.EventID == "" || e.PostID == "" || e.AuthorID == "" || e.Title == "" || e.Slug == "" {
			t.Errorf("%s: %+v", event, e)
		}
		if event == "post.rejected" && e.Reason == "" {
			t.Errorf("%s: no reason", event)
		}
	}
	var f UserFollowedEvent
	decodeSample(t, "user.followed", &f)
	if f.EventID == "" || f.FollowerID == "" || f.FollowingID == "" || f.FollowerUsername == "" {
		t.Errorf("user.followed: %+v", f)
	}
	var c CommentCreatedEvent
	decodeSample(t, "comment.created", &c)
	if c.EventID == "" || c.CommentID == "" || c.PostID == "" || c.AuthorID == "" {
		t.Errorf("comment.created: %+v", c)
	}
}
