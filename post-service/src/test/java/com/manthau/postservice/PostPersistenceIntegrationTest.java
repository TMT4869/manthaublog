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
import com.manthau.postservice.post.internal.PublicationStateController;
import com.manthau.postservice.post.submit.SubmitPostHandler;
import com.manthau.postservice.post.update.UpdatePostHandler;
import com.manthau.postservice.post.update.UpdatePostRequest;
import com.manthau.postservice.shared.exception.BadRequestException;
import com.manthau.postservice.shared.exception.ConflictException;
import com.manthau.postservice.shared.security.UserPrincipal;
import com.manthau.postservice.tag.domain.Tag;
import com.manthau.postservice.tag.domain.TagRepository;
import com.manthau.postservice.post.create.CreatePostHandler;
import com.manthau.postservice.post.create.CreatePostRequest;
import com.manthau.postservice.post.get.PostDetailDto;
import com.manthau.postservice.tag.domain.TagDto;
import com.manthau.postservice.tag.list.ListTagsHandler;
import com.manthau.postservice.tag.list.TagCount;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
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

/** docs/16 items 2-3 on a real PostgreSQL: review version, view count. */
@SpringBootTest(properties = "app.outbox.poll-interval-ms=3600000")
@Import(Containers.class)
@EnabledIfDockerAvailable
class PostPersistenceIntegrationTest {

    private static final ExecutorService POOL = Executors.newCachedThreadPool();

    @Autowired PostRepository posts;
    @Autowired CategoryRepository categories;
    @Autowired TagRepository tags;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired CreatePostHandler create;
    @Autowired UpdatePostHandler update;
    @Autowired ListTagsHandler listTags;
    @Autowired SubmitPostHandler submit;
    @Autowired ArchivePostHandler archive;
    @Autowired ApprovePostHandler approve;
    @Autowired RejectPostHandler reject;
    @Autowired ViewCountUpdatedConsumer views;
    @Autowired PublicationStateController states;

    final UserPrincipal author = new UserPrincipal(UUID.randomUUID(), "AUTHOR");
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
    void draftIsDeletedWithEverythingAttachedToIt() {
        Tag tag = tags.saveAndFlush(Tag.builder().name("T " + UUID.randomUUID()).slug("t-" + UUID.randomUUID()).build());
        Post p = post(author.userId(), PostStatus.draft, null);
        update.handle(p.getId(), new UpdatePostRequest("t", "text", null, null, "general", List.of(tag.getSlug()), null), author);
        submit.handle(p.getId(), author);
        reject.handle(p.getId(), new RejectPostRequest("typos", null), admin);

        archive.handle(p.getId(), author);

        assertThat(posts.existsById(p.getId())).isFalse();
        for (String table : List.of("post_tags", "post_review_history")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE post_id = ?", Long.class, p.getId()))
                    .as(table).isZero();
        }
        assertThat(tags.existsById(tag.getId())).isTrue();
    }

    // ---------- tags ----------

    private PostDetailDto write(String title, String... tagNames) {
        return create.handle(new CreatePostRequest(title, "text", null, null, category().getSlug(), List.of(tagNames), "en"), author);
    }

    private static List<String> slugs(PostDetailDto p) {
        return p.tags().stream().map(TagDto::slug).toList();
    }

    @Test
    void typedTagsAreCreatedOnceAndKeptApart() {
        PostDetailDto first = write("Tags", "Đời sống", " #Spring  Boot ", "C", "C++", "C#");
        assertThat(first.tags()).containsExactly(new TagDto("C", "c"), new TagDto("C#", "csharp"), new TagDto("C++", "cpp"),
                new TagDto("Spring Boot", "spring-boot"), new TagDto("Đời sống", "doi-song"));

        PostDetailDto second = write("Tags too", "spring boot", "Spring Boot", "unit " + UUID.randomUUID());
        assertThat(second.tags()).hasSize(2).contains(new TagDto("Spring Boot", "spring-boot"));

        // Keeps one, drops the others, adds one.
        PostDetailDto edited = update.handle(first.id(), new UpdatePostRequest("Tags", "text", null, null,
                category().getSlug(), List.of("C#", "Kotlin"), null), author);
        assertThat(slugs(edited)).containsExactly("csharp", "kotlin");
        assertThat(edited.version()).isEqualTo(first.version() + 1);
        assertThat(count("post_tags", posts.findById(first.id()).orElseThrow())).isEqualTo(2);

        assertThatThrownBy(() -> write("Bad", "***")).isInstanceOf(BadRequestException.class);
    }

    @Test
    void postsIntroducingTheSameTagsAtOnceShareThem() throws Exception {
        String a = "x" + UUID.randomUUID(), b = "y" + UUID.randomUUID();
        List<Future<PostDetailDto>> saved = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String[] order = i % 2 == 0 ? new String[]{a, b} : new String[]{b, a};
            saved.add(POOL.submit(() -> write("At once " + UUID.randomUUID(), order)));
        }
        for (Future<PostDetailDto> post : saved) assertThat(slugs(post.get())).containsExactly(a, b);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tags WHERE slug IN (?, ?)", Integer.class, a, b)).isEqualTo(2);
    }

    @Test
    void theTagListCountsPublicPostsOnly() {
        String name = "count" + UUID.randomUUID();
        UUID one = write("Counted", name).id();
        write("Draft", name);
        assertThat(listTags.handle()).noneMatch(t -> t.name().equals(name));

        submit.handle(one, author);
        approve.handle(one, posts.findById(one).orElseThrow().getVersion(), admin);
        assertThat(listTags.handle()).contains(new TagCount(name, name, 1));

        archive.handle(one, author);
        assertThat(listTags.handle()).noneMatch(t -> t.name().equals(name));
    }

    @Test
    void slugsSurviveVietnameseAndTitlesWithoutLatinLetters() {
        assertThat(write("Đường về nhà " + UUID.randomUUID()).slug()).startsWith("duong-ve-nha-");
        assertThat(write("日本語").slug()).startsWith("post");
    }

    @Test
    void deleteThatLosesTheRaceAgainstSubmitIsRefused() {
        Post p = post(author.userId(), PostStatus.draft, null);
        TransactionTemplate outer = new TransactionTemplate(txManager);
        TransactionTemplate other = new TransactionTemplate(txManager);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThatThrownBy(() -> outer.executeWithoutResult(_ -> {
            posts.findById(p.getId());
            other.executeWithoutResult(_ -> submit.handle(p.getId(), author));
            archive.handle(p.getId(), author);
        })).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(reload(p).getStatus()).isEqualTo(PostStatus.pending_review);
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
