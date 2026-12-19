package consumer

import (
	"encoding/json"
	"testing"
)

// Body exactly as post-service's PostEventPublisher serializes PostViewEvent (Jackson, camelCase).
func TestPostViewEventDecodesJavaPayload(t *testing.T) {
	body := `{"postId":"0b4f7f8e-2c1f-4f7e-9a51-3c1b6f0d9a10","viewerId":null,"ipHash":"ab12cd34ef56ab78","referrer":"https://google.com"}`
	var e PostViewEvent
	if err := json.Unmarshal([]byte(body), &e); err != nil {
		t.Fatal(err)
	}
	if e.PostID != "0b4f7f8e-2c1f-4f7e-9a51-3c1b6f0d9a10" {
		t.Fatalf("postId = %q", e.PostID)
	}
	if e.ViewerID != nil || e.IPHash == nil || *e.IPHash != "ab12cd34ef56ab78" || e.Referrer == nil {
		t.Fatalf("unexpected decode: %+v", e)
	}
}
