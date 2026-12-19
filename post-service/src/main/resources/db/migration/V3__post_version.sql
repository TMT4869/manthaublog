-- Monotonic moderation version of a post: bumped by every content edit and status transition,
-- never by view-count updates. Also sent as aggregateVersion in post events.
-- The DEFAULT keeps the previous application version able to insert during a rolling deploy.
ALTER TABLE posts ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;

-- Feed: newest published posts of a set of authors, id breaks ties.
CREATE INDEX IF NOT EXISTS idx_posts_feed ON posts (author_id, published_at DESC, id DESC)
    WHERE status = 'published';
