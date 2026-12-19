-- Keyset paging by (created_at, id): root comments of a post, direct replies of a comment.
CREATE INDEX IF NOT EXISTS idx_comments_roots ON comments (post_id, created_at, id) WHERE parent_id IS NULL;
CREATE INDEX IF NOT EXISTS idx_comments_replies ON comments (parent_id, created_at, id);
DROP INDEX IF EXISTS idx_comments_parent_id; -- covered by idx_comments_replies
