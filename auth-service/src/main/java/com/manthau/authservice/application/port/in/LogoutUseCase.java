package com.manthau.authservice.application.port.in;

import java.util.UUID;

public interface LogoutUseCase {
    /**
     * Ends only the given session of the user; other sessions (devices) stay logged in.
     *
     * @param sessionId session id from the access token, or {@code null} for tokens issued
     *                  before sessions existed (then nothing is revoked server-side)
     */
    void logout(UUID userId, UUID sessionId);
}
