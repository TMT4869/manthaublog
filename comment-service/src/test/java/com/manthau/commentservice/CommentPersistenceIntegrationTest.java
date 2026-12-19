package com.manthau.commentservice;

import com.manthau.commentservice.comment.create.CreateCommentHandler;
import com.manthau.commentservice.comment.create.CreateCommentRequest;
import com.manthau.commentservice.comment.delete.DeleteCommentHandler;
import com.manthau.commentservice.comment.list.CommentPage;
import com.manthau.commentservice.comment.list.CommentPageHandler;
import com.manthau.commentservice.comment.list.ListCommentsHandler;
import com.manthau.commentservice.comment.vote.CommentVoteHandler;
import com.manthau.commentservice.reaction.domain.ReactionType;
import com.manthau.commentservice.shared.exception.BadRequestException;
import com.manthau.commentservice.shared.exception.NotFoundException;
import com.manthau.commentservice.shared.exception.ServiceUnavailableException;
import com.manthau.commentservice.shared.outbox.OutboxPublisher;
import com.manthau.commentservice.shared.security.UserPrincipal;
import com.manthau.commentservice.shared.web.TraceFilter;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** docs/16 items 6, 8 and 9 on real PostgreSQL and RabbitMQ, with a stand-in for post-service. */
@SpringBootTest(properties = {
        "app.outbox.poll-interval-ms=3600000",
        "app.post-service.read-timeout=500ms"
})
@Import(Containers.class)
@EnabledIfDockerAvailable
class CommentPersistenceIntegrationTest {

    private static final String QUEUE = "notification.comment.created";
    private static HttpServer postService;
    private static volatile int postStatus;
    private static volatile long postDelayMs;

    @DynamicPropertySource
    static void postService(DynamicPropertyRegistry registry) throws Exception {
        postService = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        postService.setExecutor(Executors.newCachedThreadPool());
        postService.createContext("/api/internal/posts/", exchange -> {
            try {
                Thread.sleep(postDelayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(postStatus, -1);
            exchange.close();
        });
        postService.start();
        registry.add("app.post-service.url", () -> "http://127.0.0.1:" + postService.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        postService.stop(0);
    }

    @Autowired CreateCommentHandler create;
    @Autowired DeleteCommentHandler delete;
    @Autowired CommentPageHandler pages;
    @Autowired ListCommentsHandler oldList;
    @Autowired CommentVoteHandler votes;
    @Autowired OutboxPublisher publisher;
    @Autowired RabbitTemplate rabbit;
    @Autowired JdbcTemplate jdbc;

    final UserPrincipal user = new UserPrincipal(UUID.randomUUID(), "USER");
    final UUID post = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        postStatus = 200;
        postDelayMs = 0;
        jdbc.update("UPDATE outbox_events SET published_at = now()");
    }

    private UUID comment(UUID parent) {
        return create.handle(new CreateCommentRequest(post, parent, "text"), user).id();
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    // ---------- items 6 and 8 ----------

    @Test
    void refusedCommentsAndRepliesLeaveNoCommentAndNoEvent() {
        UUID root = comment(null);
        int comments = count("comments"), events = count("outbox_events");

        for (UUID parent : new UUID[]{null, root}) {
            postStatus = 404; // missing, draft, pending, rejected or archived
            assertThatThrownBy(() -> comment(parent)).isInstanceOf(NotFoundException.class);
            postStatus = 500;
            assertThatThrownBy(() -> comment(parent)).isInstanceOf(ServiceUnavailableException.class);
            postStatus = 200;
            postDelayMs = 1500;
            assertThatThrownBy(() -> comment(parent)).isInstanceOf(ServiceUnavailableException.class);
            postDelayMs = 0;
        }
        assertThat(count("comments")).isEqualTo(comments);
        assertThat(count("outbox_events")).isEqualTo(events);
    }

    @Test
    void commentCreatedReachesTheQueueAfterCommit() {
        UUID id;
        try (var _ = MDC.putCloseable(TraceFilter.TRACE_ID, "trace-1")) {
            id = comment(null);
        }
        assertThat(rabbit.receive(QUEUE, 300)).isNull();
        publisher.publishPending();
        Message m = rabbit.receive(QUEUE, 5000);
        assertThat(m).isNotNull();
        assertThat(new String(m.getBody())).contains(id.toString(), m.getMessageProperties().getMessageId());
        EventContract.assertMatches("comment.created", new String(m.getBody()));
    }

    // ---------- item 9 ----------

    private List<CommentPage.Item> all(UUID viewer, UUID parent, int limit) {
        List<CommentPage.Item> items = new ArrayList<>();
        String cursor = null;
        do {
            CommentPage page = parent == null ? pages.roots(post, viewer, cursor, limit) : pages.replies(parent, viewer, cursor, limit);
            assertThat(page.items()).hasSizeLessThanOrEqualTo(limit);
            items.addAll(page.items());
            cursor = page.nextCursor();
        } while (cursor != null);
        return items;
    }

    @Test
    void pagesCoverEveryCommentOnceEvenWithEqualTimestamps() {
        List<UUID> roots = new ArrayList<>();
        for (int i = 0; i < 7; i++) roots.add(comment(null));
        jdbc.update("UPDATE comments SET created_at = '2026-12-01 00:00:00' WHERE post_id = ?", post);
        UUID reply = comment(roots.getFirst()), nested = comment(reply);
        comment(roots.getFirst());

        List<CommentPage.Item> got = all(null, null, 3);
        assertThat(got).extracting(CommentPage.Item::id).containsExactlyInAnyOrderElementsOf(roots);
        assertThat(got).filteredOn(i -> i.id().equals(roots.getFirst())).singleElement()
                .extracting(CommentPage.Item::replyCount).isEqualTo(2L);
        assertThat(all(null, roots.getFirst(), 1)).hasSize(2).first().extracting(CommentPage.Item::id).isEqualTo(reply);
        assertThat(all(null, reply, 5)).extracting(CommentPage.Item::id).containsExactly(nested);

        // A comment added while the reader is between two pages shows up later, nothing is repeated.
        CommentPage first = pages.roots(post, null, null, 5);
        UUID late = comment(null);
        CommentPage rest = pages.roots(post, null, first.nextCursor(), 5);
        assertThat(rest.items()).extracting(CommentPage.Item::id).hasSize(3).contains(late)
                .doesNotContainAnyElementsOf(first.items().stream().map(CommentPage.Item::id).toList());
    }

    @Test
    void thousandsOfCommentsArePagedWithoutReadingTheWholePost() {
        // 5000 roots on only 10 distinct timestamps, 3 replies each on the first 500.
        jdbc.update("""
                INSERT INTO comments (id, post_id, author_id, parent_id, content, is_deleted, created_at, updated_at)
                SELECT gen_random_uuid(), ?, ?, NULL, 'c', false, t, t
                FROM generate_series(1, 5000) n, LATERAL (SELECT timestamp '2026-12-01' + (n % 10) * interval '1 minute') x(t)
                """, post, user.userId());
        jdbc.update("""
                INSERT INTO comments (id, post_id, author_id, parent_id, content, is_deleted, created_at, updated_at)
                SELECT gen_random_uuid(), p.post_id, p.author_id, p.id, 'r', false, p.created_at, p.created_at
                FROM (SELECT * FROM comments WHERE post_id = ? ORDER BY created_at, id LIMIT 500) p, generate_series(1, 3)
                """, post);
        jdbc.execute("ANALYZE comments");

        List<CommentPage.Item> roots = all(user.userId(), null, 100);
        assertThat(roots).hasSize(5000).extracting(CommentPage.Item::id).doesNotHaveDuplicates();
        assertThat(roots.stream().mapToLong(CommentPage.Item::replyCount).sum()).isEqualTo(1500);

        String plan = String.join("\n", jdbc.queryForList("""
                EXPLAIN (ANALYZE, COSTS OFF, TIMING OFF) SELECT * FROM comments
                WHERE post_id = ? AND parent_id IS NULL AND (created_at, id) > (timestamp '2026-12-01 00:05:00', ?)
                ORDER BY created_at, id LIMIT 21
                """, String.class, post, new UUID(0, 0)));
        assertThat(plan).contains("idx_comments_roots").doesNotContain("Sort", "Rows Removed");
    }

    @Test
    void deletedParentKeepsItsRepliesReachableAndVotesAreTheViewersOwn() {
        UUID root = comment(null), reply = comment(root);
        votes.set(reply, user.userId(), ReactionType.upvote);
        votes.set(root, user.userId(), ReactionType.downvote);
        delete.handle(root, user);

        CommentPage.Item deleted = all(user.userId(), null, 10).getFirst();
        assertThat(deleted.deleted()).isTrue();
        assertThat(deleted.content()).isNull();
        assertThat(deleted.myVote()).isNull();
        assertThat(deleted.replyCount()).isEqualTo(1);
        assertThat(all(user.userId(), root, 10).getFirst().myVote()).isEqualTo(ReactionType.upvote);
        assertThat(all(UUID.randomUUID(), root, 10).getFirst().myVote()).isNull();

        // Clients that do not page yet still get the whole tree.
        assertThat(oldList.handle(post, user.userId())).singleElement()
                .satisfies(c -> assertThat(c.replies()).singleElement()
                        .satisfies(r -> assertThat(r.id()).isEqualTo(reply)));
    }

    @Test
    void brokenCursorIsABadRequest() {
        assertThatThrownBy(() -> pages.roots(post, null, "nonsense", 10)).isInstanceOf(BadRequestException.class);
    }
}
