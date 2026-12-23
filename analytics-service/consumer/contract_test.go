package consumer

import (
	"encoding/json"
	"testing"
	"time"
)

// Body exactly as post-service's PostEventPublisher serializes PostViewEvent (Jackson, camelCase).
func TestPostViewEventDecodesJavaPayload(t *testing.T) {
	body := `{"eventId":"7d0c1c52-9f0e-4c57-8a53-6f2f0a1f4b11","authorId":"5a0e3a54-6f0c-4f59-8d5c-0f6f7f1f2a22","occurredAt":"2026-12-23T03:15:30.123456Z","postId":"0b4f7f8e-2c1f-4f7e-9a51-3c1b6f0d9a10","viewerId":null,"ipHash":"ab12cd34ef56ab78","referrer":"https://google.com"}`
	var e PostViewEvent
	if err := json.Unmarshal([]byte(body), &e); err != nil {
		t.Fatal(err)
	}
	if e.PostID != "0b4f7f8e-2c1f-4f7e-9a51-3c1b6f0d9a10" {
		t.Fatalf("postId = %q", e.PostID)
	}
	if want := time.Date(2026, 12, 23, 3, 15, 30, 123456000, time.UTC); !e.complete() || !e.OccurredAt.Equal(want) {
		t.Fatalf("incomplete: %+v", e)
	}
	if e.ViewerID != nil || e.IPHash == nil || *e.IPHash != "ab12cd34ef56ab78" || e.Referrer == nil {
		t.Fatalf("unexpected decode: %+v", e)
	}
}
