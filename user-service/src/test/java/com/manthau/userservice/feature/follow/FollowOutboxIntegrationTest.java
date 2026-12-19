package com.manthau.userservice.feature.follow;

import com.manthau.userservice.Containers;
import com.manthau.userservice.EventContract;
import com.manthau.userservice.feature.follow.internal.InternalFollowersController;
import com.manthau.userservice.feature.profile.UserService;
import com.manthau.userservice.shared.outbox.OutboxPublisher;
import com.manthau.userservice.shared.web.TraceFilter;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** docs/16 items 5 and 6: user.followed through the outbox, against a real broker and database. */
@SpringBootTest(properties = {
        "app.outbox.poll-interval-ms=3600000",
        "app.outbox.confirm-timeout-ms=2000",
        "app.posts-count.initial-delay-ms=3600000"
})
@Import(Containers.class)
@EnabledIfDockerAvailable
class FollowOutboxIntegrationTest {

    /** Owned by notification-service, which is not running here. */
    private static final String QUEUE = "notification.user.followed";

    @Autowired FollowService follows;
    @Autowired UserService users;
    @Autowired OutboxPublisher publisher;
    @Autowired RabbitTemplate rabbit;
    @Autowired RabbitMQContainer broker;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired InternalFollowersController graph;

    private UUID user() {
        UUID id = UUID.randomUUID();
        users.createProfile(id, name(id), "User");
        return id;
    }

    private static String name(UUID id) {
        return "u" + id.toString().replace("-", "").substring(0, 20);
    }

    private int pending(UUID target) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE aggregate_id = ? AND published_at IS NULL",
                Integer.class, target);
    }

    private Message receive() {
        return rabbit.receive(QUEUE, 5000);
    }

    private boolean queueIsEmpty() {
        return rabbit.receive(QUEUE, 300) == null;
    }

    @Test
    void followReachesTheQueueEvenIfItsConsumerNeverRan() {
        UUID a = user(), b = user();
        try (var _ = MDC.putCloseable(TraceFilter.TRACE_ID, "trace-1")) {
            follows.follow(a, name(b));
        }
        assertThat(queueIsEmpty()).as("nothing is sent inside the business transaction").isTrue();
        publisher.publishPending();
        Message m = receive();
        assertThat(m).isNotNull();
        EventContract.assertMatches("user.followed", new String(m.getBody()));
        assertThat(new String(m.getBody())).contains(m.getMessageProperties().getMessageId(), "trace-1");
        publisher.publishPending();
        assertThat(queueIsEmpty()).isTrue();
    }

    @Test
    void rolledBackFollowEmitsNothing() {
        UUID a = user(), b = user();
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            follows.follow(a, name(b));
            tx.setRollbackOnly();
        });
        publisher.publishPending();
        assertThat(pending(b)).isZero();
        assertThat(queueIsEmpty()).isTrue();
    }

    /** Publisher dies after the broker confirmed but before published_at is committed. */
    @Test
    void resentEventKeepsItsId() {
        UUID a = user(), b = user();
        follows.follow(a, name(b));
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            publisher.publishPending();
            tx.setRollbackOnly();
        });
        assertThat(pending(b)).isEqualTo(1);
        publisher.publishPending();
        Message first = receive(), second = receive();
        assertThat(first.getMessageProperties().getMessageId()).isEqualTo(second.getMessageProperties().getMessageId());
        assertThat(first.getBody()).isEqualTo(second.getBody());
        assertThat(pending(b)).isZero();
    }

    @Test
    void eventWaitsWhileTheBrokerIsDownAndIsSentAfterwards() throws Exception {
        UUID a = user(), b = user();
        broker.execInContainer("rabbitmqctl", "stop_app");
        try {
            follows.follow(a, name(b));
            publisher.publishPending();
            assertThat(pending(b)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE aggregate_id = ?", Integer.class, b))
                    .isPositive();
        } finally {
            broker.execInContainer("rabbitmqctl", "start_app");
            broker.execInContainer("rabbitmqctl", "await_startup");
        }
        for (int i = 0; i < 20 && pending(b) > 0; i++) {
            publisher.publishPending();
            Thread.sleep(500);
        }
        assertThat(pending(b)).isZero();
        assertThat(receive()).isNotNull();
        assertThat(queueIsEmpty()).isTrue();
    }

    @Test
    void unroutableEventStaysPending() {
        UUID a = user(), b = user();
        RabbitAdmin admin = new RabbitAdmin(rabbit);
        admin.deleteQueue(QUEUE);
        follows.follow(a, name(b));
        publisher.publishPending();
        assertThat(pending(b)).isEqualTo(1);
        rabbit.execute(ch -> {
            ch.queueDeclare(QUEUE, true, false, false, java.util.Map.of("x-dead-letter-exchange", "dlx.exchange"));
            ch.queueBind(QUEUE, "user.exchange", "user.followed");
            return null;
        });
        publisher.publishPending();
        assertThat(pending(b)).isZero();
        assertThat(receive()).isNotNull();
    }

    @Test
    void followingIdsArePagedCompletelyAndReflectUnfollow() {
        UUID a = user();
        Set<String> expected = new HashSet<>();
        UUID last = null;
        for (int i = 0; i < 5; i++) {
            last = user();
            follows.follow(a, name(last));
            expected.add(last.toString());
        }
        assertThat(following(a)).isEqualTo(expected);
        follows.unfollow(a, name(last));
        expected.remove(last.toString());
        assertThat(following(a)).isEqualTo(expected);
        assertThat(graph.following(UUID.randomUUID(), null, 2).userIds()).isEmpty();
        jdbc.update("UPDATE outbox_events SET published_at = now()"); // not under test here
    }

    private Set<String> following(UUID user) {
        Set<String> ids = new HashSet<>();
        UUID after = null;
        do {
            var page = graph.following(user, after, 2);
            assertThat(page.userIds()).hasSizeLessThanOrEqualTo(2);
            ids.addAll(page.userIds());
            after = page.nextCursor() == null ? null : UUID.fromString(page.nextCursor());
        } while (after != null);
        return ids;
    }
}
