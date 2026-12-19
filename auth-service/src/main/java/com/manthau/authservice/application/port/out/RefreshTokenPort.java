package com.manthau.authservice.application.port.out;

import com.manthau.authservice.application.dto.IssuedRefreshToken;
import com.manthau.authservice.domain.model.RefreshToken;
import com.manthau.authservice.domain.model.RefreshTokenRevokeReason;

import java.util.Optional;
import java.util.UUID;

/**
 * Refresh token storage. PostgreSQL is the only source of truth for session state.
 */
public interface RefreshTokenPort {

    /** Starts a new session: generates a raw token, stores its hash, returns the raw token and session id. */
    IssuedRefreshToken issue(UUID userId);

    /** Issues the next token of an existing session (after rotation). */
    IssuedRefreshToken issue(UUID userId, UUID sessionId);

    /**
     * Locks the session the token belongs to until the transaction ends, then reads the token,
     * whatever its state. {@link #revokeSession} takes the same lock, so a refresh and a logout of
     * one session run one after the other and the later one sees everything the first one wrote.
     */
    Optional<RefreshToken> lockSessionByRawToken(String rawToken);

    /**
     * Atomically marks the token as rotated if it is still active and not expired.
     * Returns {@code true} only for the single caller that won; concurrent callers get {@code false}.
     */
    boolean consume(UUID tokenId);

    /** Locks the session and revokes every still-active token of it. */
    void revokeSession(UUID userId, UUID sessionId, RefreshTokenRevokeReason reason);
}
