package com.manthau.postservice.post.get;

import com.manthau.postservice.post.event.PostEventPublisher;
import com.manthau.postservice.post.event.PostViewEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;

/**
 * Best-effort view tracking, isolated from the read path.
 * <ul>
 *   <li>Runs on a small bounded pool; the HTTP thread only enqueues and never waits.</li>
 *   <li>Each attempt is bounded by {@code app.view-tracking.timeout-ms}; a full queue drops the view.</li>
 *   <li>Every lost view increments {@code post.view.tracking.missed{reason=...}} and is logged.</li>
 *   <li>Dedupe (30 min per viewer) is kept; if publishing fails the dedupe key is released so the
 *       next read can count the view.</li>
 * </ul>
 */
@Component
@Slf4j
public class ViewTracker {

    private final RedisTemplate<String, Object> redisTemplate;
    private final PostEventPublisher eventPublisher;
    private final MeterRegistry meterRegistry;
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService timeouts;
    private final Counter tracked;

    @Value("${app.cache.view-dedup-ttl-minutes:30}")
    private int viewDedupTtlMinutes;

    @Value("${app.view-tracking.timeout-ms:1500}")
    private long timeoutMs;

    public ViewTracker(RedisTemplate<String, Object> redisTemplate,
                       PostEventPublisher eventPublisher,
                       MeterRegistry meterRegistry,
                       @Value("${app.view-tracking.pool-size:4}") int poolSize,
                       @Value("${app.view-tracking.queue-capacity:1000}") int queueCapacity) {
        this.redisTemplate = redisTemplate;
        this.eventPublisher = eventPublisher;
        this.meterRegistry = meterRegistry;
        this.workers = new ThreadPoolExecutor(poolSize, poolSize, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity), Thread.ofPlatform().name("view-tracking-", 0).daemon().factory(),
                new ThreadPoolExecutor.AbortPolicy());
        this.timeouts = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("view-tracking-timeout").daemon().factory());
        this.tracked = Counter.builder("post.view.tracking.published").register(meterRegistry);
    }

    /** All request-derived data must be captured by the caller; this never touches the servlet request. */
    public void trackAsync(UUID postId, UUID authorId, UUID viewerId, String ipHash, String referrer) {
        PostViewEvent view = new PostViewEvent(UUID.randomUUID(), postId, authorId, viewerId,
                viewerId == null ? ipHash : null, referrer, Instant.now());
        Future<?> future;
        try {
            future = workers.submit(() -> track(view));
        } catch (RejectedExecutionException e) {
            missed("queue_full", postId, e);
            return;
        }
        timeouts.schedule(() -> {
            if (!future.isDone() && future.cancel(true)) {
                missed("timeout", postId, null);
            }
        }, timeoutMs, TimeUnit.MILLISECONDS);
    }

    void track(PostViewEvent view) {
        UUID postId = view.postId();
        String identifier = view.viewerId() != null ? view.viewerId().toString() : view.ipHash();
        String dedupeKey = "view:dedup:" + postId + ":" + identifier;

        Boolean first;
        try {
            first = redisTemplate.opsForValue()
                    .setIfAbsent(dedupeKey, "1", Duration.ofMinutes(viewDedupTtlMinutes));
        } catch (RuntimeException e) {
            missed("redis", postId, e);
            return;
        }
        if (!Boolean.TRUE.equals(first)) return; // duplicate within the dedupe window

        try {
            eventPublisher.publishViewTracked(view);
            tracked.increment();
        } catch (RuntimeException e) {
            missed("broker", postId, e);
            try {
                redisTemplate.delete(dedupeKey);
            } catch (RuntimeException ignored) {
                // key expires by TTL
            }
        }
    }

    private void missed(String reason, UUID postId, Exception e) {
        meterRegistry.counter("post.view.tracking.missed", "reason", reason).increment();
        log.warn("View tracking missed for post {} (reason={}): {}", postId, reason,
                e != null ? e.getMessage() : "-");
    }

    @PreDestroy
    void shutdown() {
        workers.shutdown();
        timeouts.shutdownNow();
    }
}
