package com.manthau.userservice.feature.postscount;

import com.manthau.userservice.shared.idempotency.ProcessedEvents;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Keeps user_profiles.posts_count equal to the number of published posts of the author.
 * Inbox record, version check and counter change share one transaction; the post_publications row
 * lock serialises concurrent events of the same post.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PostsCountService {

    static final String CONSUMER = "user-service.posts-count";
    static final String JOB = "posts-count";
    /** Advisory lock: events take it shared, the recount takes it exclusively. */
    private static final long RECOUNT_LOCK = 16_004L;

    private final JdbcTemplate jdbc;
    private final ProcessedEvents processedEvents;

    @Transactional
    public void apply(String eventKey, PostPublication incoming) {
        jdbc.query("SELECT pg_advisory_xact_lock_shared(?)", (java.sql.ResultSet _) -> { }, RECOUNT_LOCK);
        if (!processedEvents.markProcessed(CONSUMER, eventKey)) {
            log.debug("Skip duplicate event {}", eventKey);
            return;
        }
        int change = record(incoming);
        // Before the first recount the old counter already includes posts we have no row for.
        if (change != 0 && isInitialised()) {
            jdbc.update("UPDATE user_profiles SET posts_count = GREATEST(posts_count + ?, 0) WHERE id = ?",
                    change, incoming.authorId());
        }
    }

    /**
     * Stores states read from post-service and sets every counter from the result; from then on
     * events adjust it. States older than what is already known are ignored.
     *
     * @return number of profiles whose counter was wrong
     */
    @Transactional
    public int rebuild(List<PostPublication> states) {
        jdbc.query("SELECT pg_advisory_xact_lock(?)", (java.sql.ResultSet _) -> { }, RECOUNT_LOCK);
        states.forEach(this::record);
        int corrected = jdbc.update("""
                UPDATE user_profiles u SET posts_count = c.actual
                FROM (SELECT p.id, count(pp.post_id) AS actual
                      FROM user_profiles p
                      LEFT JOIN post_publications pp ON pp.author_id = p.id AND pp.published
                      GROUP BY p.id) c
                WHERE c.id = u.id AND u.posts_count <> c.actual
                """);
        jdbc.update("INSERT INTO data_jobs (name) VALUES (?) ON CONFLICT (name) DO UPDATE SET completed_at = now()", JOB);
        return corrected;
    }

    public boolean isInitialised() {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM data_jobs WHERE name = ?)", Boolean.class, JOB));
    }

    /** Published posts already known for an author whose profile is only being created now. */
    public int publishedPosts(UUID authorId) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM post_publications WHERE author_id = ? AND published", Integer.class, authorId);
        return n != null ? n : 0;
    }

    /** @return +1 / -1 if the post became published / unpublished, 0 if nothing changed. */
    private int record(PostPublication in) {
        jdbc.update("""
                INSERT INTO post_publications (post_id, author_id, published, version) VALUES (?, ?, false, -1)
                ON CONFLICT DO NOTHING
                """, in.postId(), in.authorId());
        Map<String, Object> current = jdbc.queryForMap(
                "SELECT published, version FROM post_publications WHERE post_id = ? FOR UPDATE", in.postId());
        if (in.version() <= (Long) current.get("version")) {
            log.debug("Ignore version {} of post {}, already at {}", in.version(), in.postId(), current.get("version"));
            return 0;
        }
        jdbc.update("UPDATE post_publications SET published = ?, version = ?, updated_at = now() WHERE post_id = ?",
                in.published(), in.version(), in.postId());
        boolean was = (Boolean) current.get("published");
        return was == in.published() ? 0 : in.published() ? 1 : -1;
    }
}
