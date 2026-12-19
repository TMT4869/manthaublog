package com.manthau.authservice.application.port.out;

import com.manthau.authservice.domain.model.User;

import java.util.UUID;

public interface AccessTokenPort {
    /** Generates an access token bound to the given session (refresh token family). */
    String generate(User user, UUID sessionId);
    long expiresInSeconds();
}
