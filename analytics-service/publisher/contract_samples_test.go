package publisher

import (
	"encoding/json"
	"os"
	"reflect"
	"testing"
)

// Sample shared with post-service, see contracts/README.md.
func TestViewCountUpdatedMatchesContractSample(t *testing.T) {
	raw, err := os.ReadFile("../../contracts/events/view.count.updated.json")
	if err != nil {
		t.Skip("repository root not available")
	}
	var want, got map[string]any
	if err := json.Unmarshal(raw, &want); err != nil {
		t.Fatal(err)
	}
	b, _ := json.Marshal(ViewCountUpdatedEvent{PostID: want["postId"].(string), ViewCount: 42})
	_ = json.Unmarshal(b, &got)
	if !reflect.DeepEqual(want, got) {
		t.Fatalf("got %v, want %v", got, want)
	}
}
