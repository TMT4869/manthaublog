package buffer

import "strings"

// Redis layout (durable, reconcilable flush):
//
//	analytics:live:views              HASH  field "{postId}|{date}" -> view count (HINCRBY by consumer)
//	analytics:live:details            LIST  JSON-encoded ViewDetail (RPUSH by consumer)
//	analytics:batch:{id}:views        HASH  sealed copy of live:views (immutable once sealed)
//	analytics:batch:{id}:details      LIST  sealed copy of live:details (immutable once sealed)
//	analytics:batches:pending         SET   batch IDs sealed but not yet acknowledged
//
// Legacy (pre-batch) layout, migrated into live:views on every tick:
//
//	analytics:views:{postId}:{date}   STRING counter
const (
	liveViewsKey      = "analytics:live:views"
	liveDetailsKey    = "analytics:live:details"
	pendingBatchesKey = "analytics:batches:pending"
	legacyViewPattern = "analytics:views:*"
)

func batchViewsKey(id string) string   { return "analytics:batch:" + id + ":views" }
func batchDetailsKey(id string) string { return "analytics:batch:" + id + ":details" }

func countField(postID, date string) string { return postID + "|" + date }

func parseCountField(field string) (postID, date string, ok bool) {
	postID, date, ok = strings.Cut(field, "|")
	return postID, date, ok && postID != "" && date != ""
}
