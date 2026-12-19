package com.manthau.authservice;

import com.manthau.authservice.application.dto.RegisterCommand;
import com.manthau.authservice.application.exception.ApplicationException;
import com.manthau.authservice.application.port.out.EmailVerificationPort;
import com.manthau.authservice.application.usecase.LogoutService;
import com.manthau.authservice.application.usecase.RefreshService;
import com.manthau.authservice.application.usecase.RegisterService;
import com.manthau.authservice.infrastructure.filter.TraceFilter;
import com.manthau.authservice.infrastructure.scheduler.OutboxPublisherScheduler;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** docs/16 items 6 and 7: user.registered outbox, and refresh against logout, with two real transactions. */
@SpringBootTest(properties = {
        "spring.security.oauth2.client.registration.google.client-id=test",
        "spring.security.oauth2.client.registration.google.client-secret=test",
        "spring.security.oauth2.client.registration.github.client-id=test",
        "spring.security.oauth2.client.registration.github.client-secret=test",
        "app.outbox.poll-interval-ms=3600000"
})
@Import(Containers.class)
@EnabledIfDockerAvailable
class AuthPersistenceIntegrationTest {

    private static final ExecutorService POOL = Executors.newCachedThreadPool();

    @Autowired RegisterService register;
    @Autowired RefreshService refresh;
    @Autowired LogoutService logout;
    @Autowired OutboxPublisherScheduler publisher;
    @Autowired RabbitTemplate rabbit;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @MockitoBean EmailVerificationPort email;

    String token;
    UUID userId;
    UUID session;

    @BeforeEach
    void newSession() {
        when(email.createToken(any())).thenReturn("t");
        String name = "u" + UUID.randomUUID().toString().substring(0, 8);
        token = register.register(new RegisterCommand(name, name + "@example.com", "Secret-123456", "Name")).refreshToken();
        userId = jdbc.queryForObject("SELECT id FROM users_auth WHERE username = ?", UUID.class, name);
        session = jdbc.queryForObject("SELECT family_id FROM refresh_tokens WHERE user_id = ?", UUID.class, userId);
    }

    @AfterAll
    static void shutdown() {
        POOL.shutdownNow();
    }

    private int activeTokens() {
        return jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE family_id = ? AND NOT revoked",
                Integer.class, session);
    }

    private static void assertUnauthorized(Throwable e) {
        assertThat(e).isInstanceOf(ApplicationException.class);
        assertThat(((ApplicationException) e).getErrorCode()).isEqualTo(ApplicationException.ErrorCode.UNAUTHORIZED);
    }

    /** Runs first, holds its transaction open until second is really waiting, then lets both finish. */
    private Future<?> overlap(Runnable first, Runnable second) {
        Future<?>[] waiting = new Future<?>[1];
        new TransactionTemplate(txManager).executeWithoutResult(_ -> {
            first.run();
            waiting[0] = POOL.submit(second);
            assertThatThrownBy(() -> waiting[0].get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
        });
        return waiting[0];
    }

    @Test
    void logoutDuringRefreshAlsoRevokesTheNewToken() throws Exception {
        String[] next = new String[1];
        Future<?> loggedOut = overlap(
                () -> next[0] = refresh.refresh(token).refreshToken(),
                () -> logout.logout(userId, session));
        loggedOut.get(10, TimeUnit.SECONDS);
        assertThat(activeTokens()).isZero();
        assertThatThrownBy(() -> refresh.refresh(next[0])).satisfies(AuthPersistenceIntegrationTest::assertUnauthorized);
    }

    @Test
    void refreshDuringLogoutGetsNothing() {
        Future<?> refreshed = overlap(() -> logout.logout(userId, session), () -> refresh.refresh(token));
        assertThatThrownBy(() -> refreshed.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .cause().satisfies(AuthPersistenceIntegrationTest::assertUnauthorized);
        assertThat(activeTokens()).isZero();
    }

    @Test
    void reuseRevocationDuringRefreshAlsoRevokesTheNewToken() throws Exception {
        String second = refresh.refresh(token).refreshToken();
        jdbc.update("UPDATE refresh_tokens SET revoked_at = revoked_at - interval '1 hour' WHERE family_id = ? AND revoked", session);
        Future<?> replay = overlap(() -> refresh.refresh(second), () -> refresh.refresh(token));
        assertThatThrownBy(() -> replay.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
        assertThat(activeTokens()).isZero();
    }

    @Test
    void twoRefreshesWithTheSameTokenGiveOneNewToken() {
        Future<?> loser = overlap(() -> refresh.refresh(token), () -> refresh.refresh(token));
        assertThatThrownBy(() -> loser.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .cause().satisfies(AuthPersistenceIntegrationTest::assertUnauthorized);
        assertThat(activeTokens()).isEqualTo(1);
    }

    @Test
    void logoutEndsOnlyTheCurrentSession() {
        jdbc.update("""
                INSERT INTO refresh_tokens (id, user_id, family_id, token_hash, expires_at, revoked, created_at)
                VALUES (gen_random_uuid(), ?, gen_random_uuid(), ?, now() + interval '1 day', false, now())
                """, userId, "other-" + userId);
        logout.logout(userId, session);
        assertThat(activeTokens()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_tokens WHERE user_id = ? AND NOT revoked",
                Integer.class, userId)).isEqualTo(1);
    }

    @Test
    void registrationReachesTheQueueWithAStableIdAlsoWhenSentAgain() {
        jdbc.update("UPDATE outbox_events SET published_at = now()");
        String name = "u" + UUID.randomUUID().toString().substring(0, 8);
        try (var _ = MDC.putCloseable(TraceFilter.TRACE_ID, "trace-1")) {
            register.register(new RegisterCommand(name, name + "@example.com", "Secret-123456", "Name"));
        }
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            publisher.publishPending();
            tx.setRollbackOnly(); // died after the confirm, before the commit
        });
        publisher.publishPending();
        publisher.publishPending();

        Message first = rabbit.receive("user.registered.queue", 5000), second = rabbit.receive("user.registered.queue", 5000);
        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(rabbit.receive("user.registered.queue", 300)).isNull();
        assertThat(second.getMessageProperties().getMessageId()).isEqualTo(first.getMessageProperties().getMessageId());
        EventContract.assertMatches("user.registered", new String(first.getBody()));
    }

    @Test
    void rolledBackRegistrationEmitsNothing() {
        int before = jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class);
        String name = "u" + UUID.randomUUID().toString().substring(0, 8);
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            register.register(new RegisterCommand(name, name + "@example.com", "Secret-123456", "Name"));
            tx.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isEqualTo(before);
    }
}
