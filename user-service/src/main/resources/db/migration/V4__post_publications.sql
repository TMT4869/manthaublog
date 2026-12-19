-- What this service knows about each post: is it published, as of which post version.
-- posts_count only moves when "published" really changes, so stale or repeated events are harmless.
CREATE TABLE IF NOT EXISTS post_publications (
    post_id    UUID PRIMARY KEY,
    author_id  UUID    NOT NULL,
    published  BOOLEAN NOT NULL,
    version    BIGINT  NOT NULL,
    updated_at TIMESTAMP(6) WITH TIME ZONE NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_post_publications_author ON post_publications (author_id) WHERE published;

-- One row per finished data job. Until 'posts-count' is here, post_publications does not yet know
-- the posts published before this migration and posts_count keeps its old value.
CREATE TABLE IF NOT EXISTS data_jobs (
    name         VARCHAR(100) PRIMARY KEY,
    completed_at TIMESTAMP(6) WITH TIME ZONE NOT NULL DEFAULT now()
);
