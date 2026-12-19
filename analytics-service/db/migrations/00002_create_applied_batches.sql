-- +goose Up
-- One row per analytics batch flushed from Redis. Inserted in the same
-- transaction as the post_stats_daily upserts / post_views inserts of the
-- batch, so a batch is applied at most once even if Redis cleanup fails or the
-- worker crashes after commit. Totals allow reconciliation against Redis.
CREATE TABLE IF NOT EXISTS applied_batches (
    batch_id     VARCHAR(64) PRIMARY KEY,
    total_views  BIGINT      NOT NULL DEFAULT 0,
    stat_rows    INTEGER     NOT NULL DEFAULT 0,
    detail_rows  INTEGER     NOT NULL DEFAULT 0,
    applied_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_applied_batches_applied_at ON applied_batches (applied_at);

-- +goose Down
DROP INDEX IF EXISTS idx_applied_batches_applied_at;
DROP TABLE IF EXISTS applied_batches;
