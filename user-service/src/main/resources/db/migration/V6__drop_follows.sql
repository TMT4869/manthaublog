-- Readers no longer follow authors. user.followed was the only event this service published,
-- so its outbox goes too.
DROP TABLE follows;
DROP TABLE outbox_events;
ALTER TABLE user_profiles DROP COLUMN followers_count, DROP COLUMN following_count;
