-- Refresh token rotation: one-time-use tokens grouped into a session ("family").
-- PostgreSQL is the single source of truth for session state.
ALTER TABLE refresh_tokens ADD COLUMN IF NOT EXISTS family_id UUID;
ALTER TABLE refresh_tokens ADD COLUMN IF NOT EXISTS revoked_at TIMESTAMP(6);
ALTER TABLE refresh_tokens ADD COLUMN IF NOT EXISTS revoke_reason VARCHAR(32);

-- Existing tokens each become their own session so they keep working after deploy.
UPDATE refresh_tokens SET family_id = id WHERE family_id IS NULL;
UPDATE refresh_tokens SET revoked_at = created_at WHERE revoked AND revoked_at IS NULL;

ALTER TABLE refresh_tokens ALTER COLUMN family_id SET NOT NULL;

CREATE INDEX IF NOT EXISTS idx_refresh_tokens_family_id ON refresh_tokens (family_id);
