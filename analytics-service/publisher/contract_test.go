package publisher

import (
	"encoding/json"
	"testing"
)

// post-service decodes this into record ViewCountUpdatedEvent(UUID postId, long viewCount).
func TestViewCountUpdatedEncodesCamelCase(t *testing.T) {
	b, _ := json.Marshal(ViewCountUpdatedEvent{PostID: "p1", ViewCount: 42})
	if string(b) != `{"postId":"p1","viewCount":42}` {
		t.Fatalf("got %s", b)
	}
}
