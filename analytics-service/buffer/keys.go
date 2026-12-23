package buffer

// Redis layout (durable, reconcilable flush):
//
//	analytics:live:details            LIST  JSON-encoded View (RPUSH by consumer)
//	analytics:batch:{id}:details      LIST  sealed copy of live:details (immutable once sealed)
//	analytics:batches:pending         SET   batch IDs sealed but not yet acknowledged
const (
	liveViewsKey      = "analytics:live:details"
	pendingBatchesKey = "analytics:batches:pending"
)

func batchViewsKey(id string) string { return "analytics:batch:" + id + ":details" }
