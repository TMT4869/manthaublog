package com.manthau.postservice.library;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
class LibraryRepository {

    enum Shelf {
        BOOKMARKS("reader_bookmarks", "saved_at"),
        HISTORY("reader_history", "last_read_at");

        private final String table;
        private final String time;

        Shelf(String table, String time) {
            this.table = table;
            this.time = time;
        }
    }

    private final JdbcTemplate jdbc;

    /** Saving again keeps the first time. Returns false when there is no such published post. */
    boolean save(UUID userId, UUID postId) {
        return jdbc.update("""
                INSERT INTO reader_bookmarks (user_id, post_id, saved_at)
                SELECT ?, id, clock_timestamp() FROM posts WHERE id = ? AND status = 'published'
                ON CONFLICT (user_id, post_id) DO UPDATE SET saved_at = reader_bookmarks.saved_at
                """, userId, postId) > 0;
    }

    /** One row per post, with the latest time. Returns false when there is no such published post. */
    boolean recordRead(UUID userId, UUID postId) {
        return jdbc.update("""
                INSERT INTO reader_history (user_id, post_id, last_read_at)
                SELECT ?, id, clock_timestamp() FROM posts WHERE id = ? AND status = 'published'
                ON CONFLICT (user_id, post_id)
                DO UPDATE SET last_read_at = GREATEST(reader_history.last_read_at, excluded.last_read_at)
                """, userId, postId) > 0;
    }

    boolean isSaved(UUID userId, UUID postId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM reader_bookmarks WHERE user_id = ? AND post_id = ?)",
                Boolean.class, userId, postId));
    }

    void unsave(UUID userId, UUID postId) {
        jdbc.update("DELETE FROM reader_bookmarks WHERE user_id = ? AND post_id = ?", userId, postId);
    }

    void clearHistory(UUID userId) {
        jdbc.update("DELETE FROM reader_history WHERE user_id = ?", userId);
    }

    /** Entries whose post is published, newest first, after the cursor (null: from the start). */
    List<LibraryCursor> page(Shelf shelf, UUID userId, LibraryCursor after, int limit) {
        List<Object> args = new ArrayList<>(List.of(userId));
        String position = "";
        if (after != null) {
            position = "AND (l." + shelf.time + ", l.post_id) < (?, ?)";
            args.add(after.at().atOffset(ZoneOffset.UTC));
            args.add(after.postId());
        }
        args.add(limit);
        return jdbc.query("""
                SELECT l.%1$s, l.post_id
                FROM %2$s l JOIN posts p ON p.id = l.post_id AND p.status = 'published'
                WHERE l.user_id = ? %3$s
                ORDER BY l.%1$s DESC, l.post_id DESC
                LIMIT ?
                """.formatted(shelf.time, shelf.table, position),
                (rs, row) -> new LibraryCursor(rs.getObject(1, OffsetDateTime.class).toInstant(), rs.getObject(2, UUID.class)),
                args.toArray());
    }
}
