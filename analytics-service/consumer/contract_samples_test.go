package consumer

import (
	"encoding/json"
	"os"
	"testing"
)

// Sample shared with post-service, see contracts/README.md.
func TestPostViewEventMatchesContractSample(t *testing.T) {
	raw, err := os.ReadFile("../../contracts/events/post.view.tracked.json")
	if err != nil {
		t.Skip("repository root not available")
	}
	var e PostViewEvent
	if err := json.Unmarshal(raw, &e); err != nil || e.PostID == "" || e.IPHash == nil || e.Referrer == nil || e.ViewerID != nil {
		t.Fatalf("%+v %v", e, err)
	}
}
