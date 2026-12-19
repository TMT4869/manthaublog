package com.manthau.userservice.feature.postscount;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * One-time backfill of post_publications and posts_count from post-service, retried until it
 * succeeds. Safe next to live events (versions decide) and on several instances (same result).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PostsCountReconciler {

    private final PostsCountService postsCount;
    private final PostPublicationClient postClient;

    @Value("${app.posts-count.force-reconcile:false}")
    private boolean force;

    private volatile boolean done;

    @Scheduled(initialDelayString = "${app.posts-count.initial-delay-ms:2000}", fixedDelay = 30_000)
    public void runOnce() {
        if (done) return;
        try {
            if (force || !postsCount.isInitialised()) reconcile();
            done = true;
        } catch (RuntimeException e) {
            log.warn("posts_count backfill not finished, will retry: {}", e.getMessage());
        }
    }

    void reconcile() {
        // Read everything first: the rebuild is one short transaction and never half-applied.
        List<PostPublication> states = new ArrayList<>();
        UUID after = null;
        do {
            PostPublicationClient.Page page = postClient.page(after);
            states.addAll(page.items());
            after = page.nextCursor();
        } while (after != null);
        int corrected = postsCount.rebuild(states);
        log.info("posts_count backfill: {} posts read, {} profiles corrected", states.size(), corrected);
    }
}
