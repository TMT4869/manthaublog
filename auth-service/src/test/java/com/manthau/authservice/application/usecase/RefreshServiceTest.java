package com.manthau.authservice.application.usecase;

import com.manthau.authservice.application.dto.AuthResult;
import com.manthau.authservice.application.dto.IssuedRefreshToken;
import com.manthau.authservice.application.exception.ApplicationException;
import com.manthau.authservice.application.port.out.AccessTokenPort;
import com.manthau.authservice.application.port.out.RefreshTokenPort;
import com.manthau.authservice.application.port.out.UserPort;
import com.manthau.authservice.domain.model.RefreshToken;
import com.manthau.authservice.domain.model.RefreshTokenRevokeReason;
import com.manthau.authservice.domain.model.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RefreshServiceTest {

    private static final String RAW = "old-raw-token";

    @Mock RefreshTokenPort refreshTokenPort;
    @Mock UserPort userPort;
    @Mock AccessTokenPort accessTokenPort;

    RefreshService service;

    final UUID userId = UUID.randomUUID();
    final UUID sessionId = UUID.randomUUID();
    final UUID tokenId = UUID.randomUUID();
    final User user = User.builder().id(userId).email("a@b.c").build();

    @BeforeEach
    void setUp() {
        service = new RefreshService(refreshTokenPort, userPort, accessTokenPort);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private RefreshToken.RefreshTokenBuilder token() {
        return RefreshToken.builder().id(tokenId).userId(userId).familyId(sessionId)
                .expiresAt(now().plusDays(7)).createdAt(now());
    }

    private static void assertUnauthorized(Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOf(ApplicationException.class)
                .extracting(e -> ((ApplicationException) e).getErrorCode())
                .isEqualTo(ApplicationException.ErrorCode.UNAUTHORIZED);
    }

    @Test
    void rotatesActiveTokenWithinSameSession() {
        when(refreshTokenPort.lockSessionByRawToken(RAW)).thenReturn(Optional.of(token().build()));
        when(refreshTokenPort.consume(tokenId)).thenReturn(true);
        when(userPort.findById(userId)).thenReturn(Optional.of(user));
        when(refreshTokenPort.issue(userId, sessionId)).thenReturn(new IssuedRefreshToken("new-raw", sessionId));
        when(accessTokenPort.generate(user, sessionId)).thenReturn("access");
        when(accessTokenPort.expiresInSeconds()).thenReturn(900L);

        AuthResult result = service.refresh(RAW);

        assertThat(result.accessToken()).isEqualTo("access");
        assertThat(result.refreshToken()).isEqualTo("new-raw");
        assertThat(result.expiresInSeconds()).isEqualTo(900L);
        var order = inOrder(refreshTokenPort);
        order.verify(refreshTokenPort).consume(tokenId);
        order.verify(refreshTokenPort).issue(userId, sessionId);
    }

    @Test
    void unknownTokenIsRejected() {
        when(refreshTokenPort.lockSessionByRawToken(RAW)).thenReturn(Optional.empty());

        assertUnauthorized(() -> service.refresh(RAW));
        verify(refreshTokenPort, never()).issue(any(), any());
    }

    @Test
    void blankTokenIsRejectedWithoutLookup() {
        assertUnauthorized(() -> service.refresh(" "));
        verifyNoInteractions(refreshTokenPort);
    }

    @Test
    void expiredTokenIsRejected() {
        when(refreshTokenPort.lockSessionByRawToken(RAW))
                .thenReturn(Optional.of(token().expiresAt(now().minusSeconds(1)).build()));

        assertUnauthorized(() -> service.refresh(RAW));
        verify(refreshTokenPort, never()).consume(any());
        verify(refreshTokenPort, never()).issue(any(), any());
    }

    @Test
    void losingTheConsumeRaceIsRejectedAndIssuesNothing() {
        // Both requests read the token as active; the conditional UPDATE lets only one win.
        when(refreshTokenPort.lockSessionByRawToken(RAW)).thenReturn(Optional.of(token().build()));
        when(refreshTokenPort.consume(tokenId)).thenReturn(false);

        assertUnauthorized(() -> service.refresh(RAW));
        verify(refreshTokenPort, never()).issue(any(), any());
        verify(refreshTokenPort, never()).revokeSession(any(), any(), any());
        verifyNoInteractions(accessTokenPort);
    }

    @Test
    void tokenRotatedMomentsAgoIsRejectedButSessionKept() {
        when(refreshTokenPort.lockSessionByRawToken(RAW)).thenReturn(Optional.of(token()
                .revoked(true).revokeReason(RefreshTokenRevokeReason.ROTATED)
                .revokedAt(now().minusSeconds(1)).build()));

        assertUnauthorized(() -> service.refresh(RAW));
        verify(refreshTokenPort, never()).revokeSession(any(), any(), any());
        verify(refreshTokenPort, never()).issue(any(), any());
    }

    @Test
    void reuseOfRotatedTokenAfterGraceRevokesWholeSession() {
        when(refreshTokenPort.lockSessionByRawToken(RAW)).thenReturn(Optional.of(token()
                .revoked(true).revokeReason(RefreshTokenRevokeReason.ROTATED)
                .revokedAt(now().minus(RefreshService.REUSE_GRACE_PERIOD).minusSeconds(5)).build()));

        assertUnauthorized(() -> service.refresh(RAW));
        verify(refreshTokenPort).revokeSession(userId, sessionId, RefreshTokenRevokeReason.REUSE_DETECTED);
        verify(refreshTokenPort, never()).issue(any(), any());
    }

    @Test
    void loggedOutTokenIsRejectedWithoutReuseHandling() {
        when(refreshTokenPort.lockSessionByRawToken(RAW)).thenReturn(Optional.of(token()
                .revoked(true).revokeReason(RefreshTokenRevokeReason.LOGOUT)
                .revokedAt(now().minusDays(1)).build()));

        assertUnauthorized(() -> service.refresh(RAW));
        verify(refreshTokenPort, never()).revokeSession(any(), any(), any());
    }

    @Test
    void reuseRevocationIsNotRolledBackBy401() throws NoSuchMethodException {
        Transactional tx = RefreshService.class.getMethod("refresh", String.class)
                .getAnnotation(Transactional.class);
        assertThat(tx).isNotNull();
        assertThat(tx.noRollbackFor()).contains(ApplicationException.class);
    }

    @Test
    void secondUseAfterSuccessfulRotationIsRejected() {
        AtomicBoolean consumed = new AtomicBoolean(false);
        when(refreshTokenPort.lockSessionByRawToken(anyString())).thenAnswer(inv -> Optional.of(
                consumed.get()
                        ? token().revoked(true).revokeReason(RefreshTokenRevokeReason.ROTATED).revokedAt(now()).build()
                        : token().build()));
        when(refreshTokenPort.consume(tokenId)).thenAnswer(inv -> consumed.compareAndSet(false, true));
        when(userPort.findById(userId)).thenReturn(Optional.of(user));
        when(refreshTokenPort.issue(userId, sessionId)).thenReturn(new IssuedRefreshToken("new-raw", sessionId));
        when(accessTokenPort.generate(user, sessionId)).thenReturn("access");

        service.refresh(RAW);
        assertUnauthorized(() -> service.refresh(RAW));
        verify(refreshTokenPort, times(1)).issue(userId, sessionId);
    }

    /**
     * Two threads present the same token at the same time against a port whose consume behaves
     * like the conditional UPDATE (first caller wins). Exactly one gets a new token, the other 401.
     */
    @Test
    void concurrentRefreshWithSameTokenSucceedsExactlyOnce() throws Exception {
        AtomicBoolean revoked = new AtomicBoolean(false);
        AtomicInteger issued = new AtomicInteger();
        CountDownLatch bothRead = new CountDownLatch(2);

        RefreshTokenPort port = mock(RefreshTokenPort.class);
        when(port.lockSessionByRawToken(RAW)).thenAnswer(inv -> {
            RefreshToken snapshot = token().revoked(revoked.get()).build();
            bothRead.countDown();
            bothRead.await(5, TimeUnit.SECONDS); // both read "active" before either consumes
            return Optional.of(snapshot);
        });
        when(port.consume(tokenId)).thenAnswer(inv -> revoked.compareAndSet(false, true));
        when(port.issue(userId, sessionId)).thenAnswer(inv ->
                new IssuedRefreshToken("new-" + issued.incrementAndGet(), sessionId));
        when(userPort.findById(userId)).thenReturn(Optional.of(user));
        when(accessTokenPort.generate(any(), any())).thenReturn("access");

        RefreshService concurrentService = new RefreshService(port, userPort, accessTokenPort);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<AuthResult>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> concurrentService.refresh(RAW)));
            }
            int ok = 0;
            int unauthorized = 0;
            for (Future<AuthResult> f : futures) {
                try {
                    f.get(10, TimeUnit.SECONDS);
                    ok++;
                } catch (ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOf(ApplicationException.class);
                    assertThat(((ApplicationException) e.getCause()).getErrorCode())
                            .isEqualTo(ApplicationException.ErrorCode.UNAUTHORIZED);
                    unauthorized++;
                }
            }
            assertThat(ok).isEqualTo(1);
            assertThat(unauthorized).isEqualTo(1);
            assertThat(issued.get()).isEqualTo(1);
            verify(port, never()).revokeSession(any(), any(), any());
        } finally {
            pool.shutdownNow();
        }
    }
}
