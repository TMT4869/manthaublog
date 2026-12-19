package consumer

import (
	"encoding/json"
	"os"
	"testing"
)

// The broker topology has one source, ops/rabbitmq/definitions.json; what this service declares
// must be in it, or a queue would be missing until this service starts for the first time.
func TestTopologyMatchesDefinitions(t *testing.T) {
	raw, err := os.ReadFile("../../ops/rabbitmq/definitions.json")
	if err != nil {
		t.Skip("repository root not available")
	}
	var defs struct {
		Queues []struct {
			Name      string         `json:"name"`
			Arguments map[string]any `json:"arguments"`
		} `json:"queues"`
		Bindings []struct {
			Source      string `json:"source"`
			Destination string `json:"destination"`
			RoutingKey  string `json:"routing_key"`
		} `json:"bindings"`
	}
	if err := json.Unmarshal(raw, &defs); err != nil {
		t.Fatal(err)
	}
	queues := map[string]map[string]any{}
	for _, q := range defs.Queues {
		queues[q.Name] = q.Arguments
	}
	_ = defs.Bindings // media queues are addressed by name
	if args, ok := queues["media.process"]; !ok || len(args) != 0 {
		t.Errorf("media.process: %v", args)
	}
	if args := queues["media.process.retry"]; args["x-dead-letter-routing-key"] != "media.process" {
		t.Errorf("media.process.retry: %v", args)
	}
}
