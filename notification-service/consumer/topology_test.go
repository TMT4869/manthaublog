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
	bound := map[binding]bool{}
	for _, b := range defs.Bindings {
		bound[binding{b.Destination, b.Source, b.RoutingKey}] = true
	}
	for _, b := range []binding{qPostSubmitted, qPostApproved, qPostRejected, qUserFollowed, qCommentCreated} {
		if !bound[b] {
			t.Errorf("binding %+v is not in definitions.json", b)
		}
		if queues[b.queue]["x-dead-letter-exchange"] != dlxExchange {
			t.Errorf("%s: arguments %v", b.queue, queues[b.queue])
		}
	}
	for _, q := range []string{qPostSubmitted.queue, qPostApproved.queue, qPostRejected.queue, qUserFollowed.queue,
		qCommentCreated.queue, queueEmailSend, queueNewsletter} {
		args, ok := queues[q+".retry"]
		if !ok || args["x-dead-letter-exchange"] != "" || args["x-dead-letter-routing-key"] != q {
			t.Errorf("%s.retry: arguments %v", q, args)
		}
	}
}
