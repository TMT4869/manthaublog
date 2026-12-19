package com.manthau.authservice.domain.model;

import lombok.Builder;
import lombok.Getter;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One refresh token. Tokens that descend from the same login share a {@code familyId},
 * which identifies the session.
 */
@Getter
@Builder
public class RefreshToken {
    private UUID id;
    private UUID userId;
    private UUID familyId;
    private LocalDateTime expiresAt;

    @Builder.Default
    private boolean revoked = false;

    private LocalDateTime revokedAt;
    private RefreshTokenRevokeReason revokeReason;
    private LocalDateTime createdAt;

    public boolean isExpired(LocalDateTime now) {
        return !expiresAt.isAfter(now);
    }

    /**
     * A rotated token presented again after the grace period means the token was copied:
     * either the attacker or the legitimate client holds a stale copy.
     * Inside the grace period it is most likely a benign race between two refreshes.
     */
    public boolean isReplayAfterRotation(LocalDateTime now, Duration gracePeriod) {
        return revoked
                && revokeReason == RefreshTokenRevokeReason.ROTATED
                && revokedAt != null
                && revokedAt.plus(gracePeriod).isBefore(now);
    }
}
