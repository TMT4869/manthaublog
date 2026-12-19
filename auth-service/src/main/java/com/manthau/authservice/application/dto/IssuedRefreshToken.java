package com.manthau.authservice.application.dto;

import java.util.UUID;

/** A freshly issued raw refresh token and the session (family) it belongs to. */
public record IssuedRefreshToken(String rawToken, UUID sessionId) {}
