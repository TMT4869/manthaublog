-- The role each account has in auth-service, from user.role.changed. No row: never changed, a READER.
-- Separate from user_profiles because the event may arrive before the profile exists.
CREATE TABLE account_roles (
    user_id    UUID PRIMARY KEY,
    role       VARCHAR(20) NOT NULL,
    version    BIGINT      NOT NULL, -- aggregateVersion of the event; older events are ignored
    updated_at TIMESTAMP(6) WITH TIME ZONE NOT NULL DEFAULT now()
);
