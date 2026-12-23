-- +goose Up
-- viewed_at was written in UTC without saying so.
ALTER TABLE post_views ALTER COLUMN viewed_at TYPE TIMESTAMPTZ USING viewed_at AT TIME ZONE 'UTC';
-- Both are NULL for rows that only hold a reading time. An event counts once.
ALTER TABLE post_views ADD COLUMN event_id UUID UNIQUE, ADD COLUMN author_id UUID;

-- The unique event ID replaces the batch ID as the guard against counting twice.
DROP TABLE applied_batches;

-- Every view of an author's posts, guests included.
CREATE TABLE author_views_total (
    author_id UUID PRIMARY KEY,
    views     BIGINT NOT NULL
);

-- Which posts a signed-in reader opened on which day (Asia/Ho_Chi_Minh). Without the author's own reads.
CREATE TABLE author_reads (
    month      DATE NOT NULL, -- first day of the month of local_date
    author_id  UUID NOT NULL,
    viewer_id  UUID NOT NULL,
    local_date DATE NOT NULL,
    post_id    UUID NOT NULL,
    PRIMARY KEY (month, author_id, viewer_id, local_date, post_id)
);

-- +goose Down
DROP TABLE author_reads;
DROP TABLE author_views_total;
CREATE TABLE applied_batches (
    batch_id     VARCHAR(64) PRIMARY KEY,
    total_views  BIGINT      NOT NULL DEFAULT 0,
    stat_rows    INTEGER     NOT NULL DEFAULT 0,
    detail_rows  INTEGER     NOT NULL DEFAULT 0,
    applied_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX idx_applied_batches_applied_at ON applied_batches (applied_at);
ALTER TABLE post_views DROP COLUMN event_id, DROP COLUMN author_id;
ALTER TABLE post_views ALTER COLUMN viewed_at TYPE TIMESTAMP USING viewed_at AT TIME ZONE 'UTC';
