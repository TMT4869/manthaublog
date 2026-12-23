package com.manthau.postservice.post.get;

import com.manthau.postservice.post.event.PostEventPublisher;
import com.manthau.postservice.post.event.PostViewEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Item 2: tracking failures never reach the reader, are bounded in time, and are observable. */
@ExtendWith(MockitoExtension.class)
class ViewTrackerTest {

    @Mock RedisTemplate<String, Object> redis;
    @Mock ValueOperations<String, Object> values;
    @Mock PostEventPublisher publisher;
    SimpleMeterRegistry meters;
    ViewTracker tracker;

    final UUID postId = UUID.randomUUID();
    final UUID authorId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        tracker = new ViewTracker(redis, publisher, meters, 1, 10);
        ReflectionTestUtils.setField(tracker, "viewDedupTtlMinutes", 30);
        ReflectionTestUtils.setField(tracker, "timeoutMs", 200L);
        lenient().when(redis.opsForValue()).thenReturn(values);
    }

    @AfterEach
    void tearDown() {
        tracker.shutdown();
    }

    private PostViewEvent view(UUID viewerId) {
        return new PostViewEvent(UUID.randomUUID(), postId, authorId, viewerId, viewerId == null ? "iphash" : null,
                "https://ref", Instant.now());
    }

    private double missed(String reason) {
        var c = meters.find("post.view.tracking.missed").tag("reason", reason).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void firstViewIsPublished() {
        when(values.setIfAbsent(anyString(), any(), any(Duration.class))).thenReturn(true);
        PostViewEvent view = view(null);
        tracker.track(view);
        verify(publisher).publishViewTracked(view);
    }

    /** The address of a signed-in reader is not sent. */
    @Test
    void theEventSaysWhoReadWhatAndWhen() {
        when(values.setIfAbsent(anyString(), any(), any(Duration.class))).thenReturn(true);
        UUID viewer = UUID.randomUUID();
        Instant before = Instant.now();
        tracker.trackAsync(postId, authorId, viewer, "iphash", null);
        ArgumentCaptor<PostViewEvent> sent = ArgumentCaptor.forClass(PostViewEvent.class);
        verify(publisher, timeout(2000)).publishViewTracked(sent.capture());
        assertThat(sent.getValue()).usingRecursiveComparison().ignoringFields("eventId", "occurredAt")
                .isEqualTo(new PostViewEvent(null, postId, authorId, viewer, null, null, null));
        assertThat(sent.getValue().eventId()).isNotNull();
        assertThat(sent.getValue().occurredAt()).isBetween(before, Instant.now());
    }

    @Test
    void duplicateWithinWindowIsNotPublished() {
        when(values.setIfAbsent(anyString(), any(), any(Duration.class))).thenReturn(false);
        tracker.track(view(UUID.randomUUID()));
        verifyNoInteractions(publisher);
    }

    @Test
    void redisFailureIsSwallowedAndCounted() {
        when(values.setIfAbsent(anyString(), any(), any(Duration.class)))
                .thenThrow(new RedisConnectionFailureException("down"));
        tracker.track(view(null));
        verifyNoInteractions(publisher);
        assertThat(missed("redis")).isEqualTo(1);
    }

    @Test
    void brokerFailureReleasesDedupeKeySoNextReadCounts() {
        when(values.setIfAbsent(anyString(), any(), any(Duration.class))).thenReturn(true);
        doThrow(new AmqpConnectException(new RuntimeException("down"))).when(publisher).publishViewTracked(any());
        tracker.track(view(null));
        verify(redis).delete("view:dedup:" + postId + ":iphash");
        assertThat(missed("broker")).isEqualTo(1);
    }

    @Test
    void slowTrackingTimesOutWithoutBlockingCaller() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        when(values.setIfAbsent(anyString(), any(), any(Duration.class))).thenAnswer(inv -> {
            release.await(5, TimeUnit.SECONDS); // hung Redis
            return true;
        });

        long start = System.nanoTime();
        tracker.trackAsync(postId, authorId, null, "iphash", null);
        long callerMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(callerMs).isLessThan(100);

        Thread.sleep(400);
        assertThat(missed("timeout")).isEqualTo(1);
        release.countDown();
    }
}
