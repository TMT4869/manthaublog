-- Nothing ever updated this counter; GET /api/tags counts the published posts instead.
DROP INDEX idx_tags_posts_count;
ALTER TABLE tags DROP COLUMN posts_count;
