package com.manthau.postservice;

import com.manthau.postservice.admin.approve.ApprovePostHandler;
import com.manthau.postservice.admin.reject.RejectPostHandler;
import com.manthau.postservice.admin.reject.RejectPostRequest;
import com.manthau.postservice.category.domain.Category;
import com.manthau.postservice.category.domain.CategoryRepository;
import com.manthau.postservice.post.archive.ArchivePostHandler;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.domain.PostStatus;
import com.manthau.postservice.post.event.ViewCountUpdatedConsumer;
import com.manthau.postservice.post.event.ViewCountUpdatedEvent;
import com.manthau.postservice.post.feed.FeedHandler;
import com.manthau.postservice.post.feed.FollowingClient;
import com.manthau.postservice.post.internal.PublicationStateController;
import com.manthau.postservice.post.list.PostSummaryDto;
import com.manthau.postservice.post.submit.SubmitPostHandler;
import com.manthau.postservice.post.update.UpdatePostHandler;
import com.manthau.postservice.post.update.UpdatePostRequest;
import com.manthau.postservice.shared.exception.BadRequestException;
import com.manthau.postservice.shared.exception.ConflictException;
import com.manthau.postservice.shared.exception.ServiceUnavailableException;
import com.manthau.postservice.shared.security.UserPrincipal;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** docs/16 items 1-3 on a real PostgreSQL: feed, review version, view count. */
@SpringBootTest(properties = "app.outbox.poll-interval-ms=3600000")
@Import(Containers.class)
@EnabledIfDockerAvailable
class PostPersistenceIntegrationTest {

    private static final ExecutorService POOL = Executors.newCachedThreadPool();

    @Autowired PostRepository posts;
    @Autowired CategoryRepository categories;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired UpdatePostHandler update;
    @Autowired SubmitPostHandler submit;
    @Autowired ArchivePostHandler archive;
    @Autowired ApprovePostHandler approve;
    @Autowired RejectPostHandler reject;
    @Autowired ViewCountUpdatedConsumer views;
    @Autowired FeedHandler feed;
    @Autowired PublicationStateController states;
    @MockitoBean FollowingClient following;

    final UserPrincipal author = new UserPrincipal(UUID.randomUUID(), "USER");
    final UserPrincipal admin = new UserPrincipal(UUID.randomUUID(), "ADMIN");

    @AfterAll
    static void shutdown() {
        POOL.shutdownNow();
    }

    private Post post(UUID authorId, PostStatus status, Instant publishedAt) {
        String slug = "p-" + UUID.randomUUID();
        return posts.saveAndFlush(Post.builder().authorId(authorId).title(slug).slug(slug).content("text")
                .language("en").category(category()).status(status).publishedAt(publishedAt).readingTimeMinutes((short) 1).build());
    }

    private Category category() {
        return categories.findAll().stream().findFirst().orElseGet(() ->
                categories.saveAndFlush(Category.builder().name("General").slug("general").build()));
    }

    private Post reload(Post p) {
        return posts.findById(p.getId()).orElseThrow();
    }

    private static UpdatePostRequest title(String title) {
        return new UpdatePostRequest(title, "text", null, null, "general", List.of(), null);
    }

    private int count(String table, Post p) {
        String column = table.equals("outbox_events") ? "aggregate_id" : "post_id";
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, p.getId());
    }

    // ---------- item 2 ----------

    @Test
    void contentAndEveryTransitionBumpTheVersionButViewsDoNot() {
        Post p = post(author.userId(), PostStatus.draft, null);
        long v = reload(p).getVersion();
        update.handle(p.getId(), title("edited"), author);
        assertThat(reload(p).getVersion()).isEqualTo(v + 1);
        submit.handle(p.getId(), author);
        assertThat(reload(p).getVersion()).isEqualTo(v + 2);
        approve.handle(p.getId(), v + 2, admin);
        assertThat(reload(p).getVersion()).isEqualTo(v + 3);
        views.consume(new ViewCountUpdatedEvent(p.getId(), 5));
        assertThat(reload(p).getVersion()).isEqualTo(v + 3);
        archive.handle(p.getId(), author);
        assertThat(reload(p).getVersion()).isEqualTo(v + 4);
        assertThat(reload(p).getViewCount()).isEqualTo(5);
        assertThat(jdbc.queryForList("""
                SELECT (payload->>'aggregateVersion')::bigint FROM outbox_events
                WHERE aggregate_id = ? ORDER BY created_at""", Long.class, p.getId())).containsExactly(v + 2, v + 3, v + 4);
    }

    @Test
    void pendingPostCannotBeEdited() {
        Post p = post(author.userId(), PostStatus.pending_review, null);
        assertThatThrownBy(() -> update.handle(p.getId(), title("sneaky"), author)).isInstanceOf(BadRequestException.class);
    }

    /** The edit read the draft, then the submit committed: the edit must not change what is under review. */
    @Test
    void saveThatLosesTheRaceAgainstSubmitIsRefused() {
        Post p = post(author.userId(), PostStatus.draft, null);
        TransactionTemplate outer = new TransactionTemplate(txManager);
        TransactionTemplate other = new TransactionTemplate(txManager);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThatThrownBy(() -> outer.executeWithoutResult(_ -> {
            posts.findById(p.getId());
            other.executeWithoutResult(_ -> submit.handle(p.getId(), author));
            update.handle(p.getId(), title("too late"), author);
        })).isInstanceOf(OptimisticLockingFailureException.class);

        assertThat(reload(p).getTitle()).isEqualTo(p.getTitle());
        assertThat(reload(p).getStatus()).isEqualTo(PostStatus.pending_review);
    }

    @Test
    void decisionOnAnOlderVersionConflictsAndLeavesNothingBehind() {
        Post p = post(author.userId(), PostStatus.draft, null);
        submit.handle(p.getId(), author);
        long read = reload(p).getVersion();
        // Another admin rejects, the author rewrites and resubmits: pending again, other content.
        reject.handle(p.getId(), new RejectPostRequest("typo", read), admin);
        update.handle(p.getId(), title("rewritten"), author);
        submit.handle(p.getId(), author);
        int history = count("post_review_history", p), outbox = count("outbox_events", p);

        assertThatThrownBy(() -> approve.handle(p.getId(), read, admin)).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> reject.handle(p.getId(), new RejectPostRequest("x", read), admin))
                .isInstanceOf(ConflictException.class);

        assertThat(count("post_review_history", p)).isEqualTo(history);
        assertThat(count("outbox_events", p)).isEqualTo(outbox);
        assertThat(reload(p).getStatus()).isEqualTo(PostStatus.pending_review);
        approve.handle(p.getId(), reload(p).getVersion(), admin);
        assertThat(reload(p).getStatus()).isEqualTo(PostStatus.published);
    }

    // ---------- item 3 ----------

    @Test
    void lateSmallerTotalsAreIgnored() {
        Post p = post(author.userId(), PostStatus.published, Instant.now());
        for (long total : new long[]{12, 12, 9}) views.consume(new ViewCountUpdatedEvent(p.getId(), total));
        assertThat(reload(p).getViewCount()).isEqualTo(12);
    }

    @Test
    void archiveAndViewUpdateInParallelKeepBothChanges() throws Exception {
        for (boolean archiveFirst : new boolean[]{true, false}) {
            Post p = post(author.userId(), PostStatus.published, Instant.now());
            Runnable doArchive = () -> archive.handle(p.getId(), author);
            Runnable doViews = () -> views.consume(new ViewCountUpdatedEvent(p.getId(), 12));
            Runnable first = archiveFirst ? doArchive : doViews, second = archiveFirst ? doViews : doArchive;

            Future<?>[] blocked = new Future<?>[1];
            new TransactionTemplate(txManager).executeWithoutResult(_ -> {
                first.run();
                blocked[0] = POOL.submit(second);
                // Waits for our row lock: the two really overlap.
                assertThatThrownBy(() -> blocked[0].get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            });
            blocked[0].get(10, TimeUnit.SECONDS);

            assertThat(reload(p).getStatus()).isEqualTo(PostStatus.archived);
            assertThat(reload(p).getViewCount()).isEqualTo(12);
        }
    }

    // ---------- item 1 ----------

    @Test
    void feedShowsPublishedPostsOfFollowedAuthorsNewestFirstWithStableOrder() {
        UUID viewer = UUID.randomUUID(), other = UUID.randomUUID();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), stranger = UUID.randomUUID();
        Instant t = Instant.parse("2026-12-01T00:00:00Z");
        List<Post> sameTime = new ArrayList<>(List.of(post(a, PostStatus.published, t), post(b, PostStatus.published, t),
                post(a, PostStatus.published, t)));
        Post newest = post(b, PostStatus.published, t.plusSeconds(60));
        post(a, PostStatus.draft, null);
        post(a, PostStatus.archived, t.plusSeconds(90));
        Post foreign = post(stranger, PostStatus.published, t.plusSeconds(120));

        List<UUID> many = new ArrayList<>(List.of(a, b));
        for (int i = 0; i < 3000; i++) many.add(UUID.randomUUID()); // more authors than one internal page
        when(following.followedBy(viewer)).thenReturn(many);
        when(following.followedBy(other)).thenReturn(List.of(stranger));

        Page<PostSummaryDto> first = feed.handle(viewer, 0, 2), second = feed.handle(viewer, 1, 2);
        List<UUID> expected = jdbc.queryForList(
                "SELECT id FROM posts WHERE author_id IN (?, ?) AND status = 'published' ORDER BY published_at DESC, id DESC",
                UUID.class, a, b);
        List<UUID> got = new ArrayList<>(first.map(PostSummaryDto::id).getContent());
        got.addAll(second.map(PostSummaryDto::id).getContent());
        assertThat(got).isEqualTo(expected).hasSize(4).startsWith(newest.getId())
                .containsAll(sameTime.stream().map(Post::getId).toList());
        assertThat(first.getTotalElements()).isEqualTo(4);

        assertThat(feed.handle(other, 0, 20).map(PostSummaryDto::id).getContent()).containsExactly(foreign.getId());
    }

    @Test
    void feedTellsNoAuthorsFromLookupFailure() {
        UUID viewer = UUID.randomUUID();
        when(following.followedBy(viewer)).thenReturn(List.of());
        Page<PostSummaryDto> empty = feed.handle(viewer, 0, 20);
        assertThat(empty.getContent()).isEmpty();
        assertThat(empty.getSize()).isEqualTo(20);
        when(following.followedBy(any())).thenThrow(new ServiceUnavailableException("down", null));
        assertThatThrownBy(() -> feed.handle(viewer, 0, 20)).isInstanceOf(ServiceUnavailableException.class);
    }

    @Test
    void publicationStatesPageThroughEveryPost() {
        Post p = post(author.userId(), PostStatus.published, Instant.now());
        post(author.userId(), PostStatus.draft, null);
        List<UUID> seen = new ArrayList<>();
        UUID after = null;
        do {
            var page = states.page(after, 1);
            page.items().forEach(s -> seen.add(s.postId()));
            after = page.nextCursor();
        } while (after != null);
        assertThat(seen).hasSize((int) posts.count()).doesNotHaveDuplicates();
        assertThat(states.one(p.getId()).published()).isTrue();
    }
}
