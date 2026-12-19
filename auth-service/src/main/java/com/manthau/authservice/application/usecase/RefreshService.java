package com.manthau.authservice.application.usecase;

import com.manthau.authservice.application.dto.AuthResult;
import com.manthau.authservice.application.exception.ApplicationException;
import com.manthau.authservice.application.port.in.RefreshUseCase;
import com.manthau.authservice.application.port.out.AccessTokenPort;
import com.manthau.authservice.application.port.out.RefreshTokenPort;
import com.manthau.authservice.application.port.out.UserPort;
import com.manthau.authservice.domain.model.RefreshToken;
import com.manthau.authservice.domain.model.RefreshTokenRevokeReason;
import com.manthau.authservice.domain.model.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * Rotating, one-time-use refresh tokens. The old token is consumed and the new one issued in the
 * same transaction, under the session lock that logout and reuse revocation also take: of two
 * concurrent requests with the same token only one gets a new token and the other gets 401, and a
 * logout can never miss a token that a concurrent refresh is about to issue.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RefreshService implements RefreshUseCase {

    /**
     * A rotated token presented again within this window is treated as a benign race (two tabs
     * refreshing at once): rejected, but the session is kept. After it, the session is revoked.
     */
    static final Duration REUSE_GRACE_PERIOD = Duration.ofSeconds(10);

    private static final String INVALID_TOKEN = "Invalid or expired refresh token";

    private final RefreshTokenPort refreshTokenPort;
    private final UserPort userPort;
    private final AccessTokenPort accessTokenPort;

    @Override
    // Commit on 401 so that a session revoked by reuse detection stays revoked.
    @Transactional(noRollbackFor = ApplicationException.class)
    public AuthResult refresh(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw ApplicationException.unauthorized(INVALID_TOKEN);
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        RefreshToken token = refreshTokenPort.lockSessionByRawToken(rawRefreshToken)
                .orElseThrow(() -> ApplicationException.unauthorized(INVALID_TOKEN));

        if (token.isRevoked()) {
            if (token.isReplayAfterRotation(now, REUSE_GRACE_PERIOD)) {
                log.warn("Refresh token reuse detected for user {} session {}; revoking session",
                        token.getUserId(), token.getFamilyId());
                refreshTokenPort.revokeSession(
                        token.getUserId(), token.getFamilyId(), RefreshTokenRevokeReason.REUSE_DETECTED);
            }
            throw ApplicationException.unauthorized(INVALID_TOKEN);
        }
        if (token.isExpired(now)) {
            throw ApplicationException.unauthorized(INVALID_TOKEN);
        }
        // Atomic check-and-revoke: loses (returns false) if a concurrent refresh consumed it first.
        if (!refreshTokenPort.consume(token.getId())) {
            throw ApplicationException.unauthorized(INVALID_TOKEN);
        }

        User user = userPort.findById(token.getUserId())
                .orElseThrow(() -> ApplicationException.unauthorized(INVALID_TOKEN));

        var next = refreshTokenPort.issue(user.getId(), token.getFamilyId());
        String accessToken = accessTokenPort.generate(user, next.sessionId());

        return new AuthResult(accessToken, next.rawToken(), accessTokenPort.expiresInSeconds());
    }
}
