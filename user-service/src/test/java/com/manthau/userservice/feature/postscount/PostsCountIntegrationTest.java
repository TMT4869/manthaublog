package com.manthau.userservice.feature.postscount;

import com.manthau.userservice.Containers;
import com.manthau.userservice.EventContract;
import com.manthau.userservice.feature.profile.UserRegisteredEvent;
import com.manthau.userservice.feature.profile.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** docs/16 item 4 on a real PostgreSQL: posts_count under reordering, duplicates and backfill. */
@SpringBootTest(properties = {
        "app.outbox.poll-interval-ms=3600000",
        "app.posts-count.initial-delay-ms=3600000" // the tests run the backfill themselves
})
@Import(Containers.class)
@EnabledIfDockerAvailable
class PostsCountIntegrationTest {

    @Autowired PostEventConsumer consumer;
    @Autowired PostsCountReconciler reconciler;
    @Autowired UserService users;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean PostPublicationClient postService;

    final UUID author = UUID.randomUUID();
    final UUID post = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM data_jobs");
        jdbc.update("DELETE FROM post_publications");
        users.createProfile(author, "u" + author.toString().substring(0, 8), "Author");
    }

    private void backfill(PostPublication... states) {
        // Two pages, to cover the cursor.
        UUID cursor = UUID.randomUUID();
        when(postService.page(null)).thenReturn(new PostPublicationClient.Page(List.of(states), cursor));
        when(postService.page(cursor)).thenReturn(new PostPublicationClient.Page(List.of(), null));
        reconciler.reconcile();
    }

    private PostStatusEvent event(long version) {
        return new PostStatusEvent(UUID.randomUUID().toString(), post, author, version);
    }

    private int postsCount() {
        return jdbc.queryForObject("SELECT posts_count FROM user_profiles WHERE id = ?", Integer.class, author);
    }

    @Test
    void lateAndRepeatedEventsDoNotChangeTheCounter() {
        backfill();
        PostStatusEvent approveV2 = event(2), archiveV3 = event(3);
        consumer.onPostArchived(archiveV3);
        assertThat(postsCount()).isZero();
        consumer.onPostApproved(approveV2);
        assertThat(postsCount()).isZero();
        consumer.onPostArchived(archiveV3);
        consumer.onPostApproved(approveV2);
        assertThat(postsCount()).isZero();
        consumer.onPostApproved(event(5));
        assertThat(postsCount()).isEqualTo(1);
        consumer.onPostArchived(event(6));
        assertThat(postsCount()).isZero();
    }

    @Test
    void postsPublishedBeforeTheMigrationAreNeitherLostNorCountedTwice() {
        UUID other = UUID.randomUUID();
        // State before the upgrade: the old consumer counted two published posts, plus one error.
        jdbc.update("UPDATE user_profiles SET posts_count = 3 WHERE id = ?", author);

        // Old event without version, still in the queue at deploy time, for an already counted post.
        when(postService.get(post)).thenReturn(new PostPublication(post, author, true, 0));
        consumer.onPostApproved(new PostStatusEvent("old-" + post, post, author, null));
        assertThat(postsCount()).as("untouched until the backfill ran").isEqualTo(3);

        backfill(new PostPublication(post, author, true, 0), new PostPublication(other, author, true, 0));
        assertThat(postsCount()).isEqualTo(2);

        when(postService.get(other)).thenReturn(new PostPublication(other, author, true, 0));
        consumer.onPostApproved(new PostStatusEvent(null, other, author, null));
        assertThat(postsCount()).isEqualTo(2);

        consumer.onPostArchived(event(1));
        assertThat(postsCount()).isEqualTo(1);
        // A backfill that read post-service before that archive must not bring the post back.
        backfill(new PostPublication(post, author, true, 0), new PostPublication(other, author, true, 0));
        assertThat(postsCount()).isEqualTo(1);
    }

    @Test
    void failedBackfillIsRetriedAndLeavesTheCounterAlone() {
        jdbc.update("UPDATE user_profiles SET posts_count = 7 WHERE id = ?", author);
        when(postService.page(any())).thenThrow(new IllegalStateException("post-service down"));
        reconciler.runOnce();
        assertThat(postsCount()).isEqualTo(7);
        reset(postService);
        when(postService.page(null)).thenReturn(new PostPublicationClient.Page(
                List.of(new PostPublication(post, author, true, 1)), null));
        reconciler.runOnce();
        assertThat(postsCount()).isEqualTo(1);
    }

    @Test
    void concurrentListenersAgreeOnTheResult() throws Exception {
        backfill();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 25; round++) {
                UUID p = UUID.randomUUID();
                int before = postsCount();
                boolean endsPublished = round % 2 == 0;
                List<Callable<Void>> work = new ArrayList<>();
                for (long v = 1; v <= 6; v++) {
                    // odd versions approve, even versions archive; the last one decides
                    if (v == 6 && endsPublished) break;
                    boolean approve = v % 2 == 1;
                    PostStatusEvent e = new PostStatusEvent(UUID.randomUUID().toString(), p, author, v);
                    Callable<Void> c = () -> {
                        if (approve) consumer.onPostApproved(e); else consumer.onPostArchived(e);
                        return null;
                    };
                    work.add(c);
                    work.add(c); // delivered twice, possibly at the same time
                }
                java.util.Collections.shuffle(work);
                for (Future<Void> f : pool.invokeAll(work)) f.get(20, TimeUnit.SECONDS);
                assertThat(postsCount() - before).as("round %d", round).isEqualTo(endsPublished ? 1 : 0);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void consumedEventsMatchTheContract() {
        ObjectMapper mapper = new ObjectMapper();
        PostStatusEvent approved = mapper.readValue(EventContract.sample("post.approved"), PostStatusEvent.class);
        assertThat(approved.aggregateVersion()).isEqualTo(2);
        assertThat(approved).hasNoNullFieldsOrProperties();
        assertThat(mapper.readValue(EventContract.sample("post.archived"), PostStatusEvent.class)).hasNoNullFieldsOrProperties();
        UserRegisteredEvent registered = mapper.readerFor(UserRegisteredEvent.class)
                .without(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .readValue(EventContract.sample("user.registered"));
        assertThat(registered.getUserId()).isNotNull();
        assertThat(registered.getUsername()).isEqualTo("alice");
    }
}
