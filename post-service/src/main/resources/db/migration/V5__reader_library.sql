-- Private to each reader: saved posts and the last time each post was read. user_id belongs to
-- auth-service. Rows of a post that is archived stay, but the API lists published posts only.
CREATE TABLE reader_bookmarks (
    user_id UUID NOT NULL,
    post_id UUID NOT NULL REFERENCES posts (id) ON DELETE CASCADE,
    saved_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    PRIMARY KEY (user_id, post_id)
);

CREATE INDEX idx_reader_bookmarks_recent ON reader_bookmarks (user_id, saved_at DESC, post_id DESC);

CREATE TABLE reader_history (
    user_id UUID NOT NULL,
    post_id UUID NOT NULL REFERENCES posts (id) ON DELETE CASCADE,
    last_read_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    PRIMARY KEY (user_id, post_id)
);

CREATE INDEX idx_reader_history_recent ON reader_history (user_id, last_read_at DESC, post_id DESC);
