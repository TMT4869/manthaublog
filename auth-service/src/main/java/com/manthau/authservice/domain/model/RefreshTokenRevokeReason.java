package com.manthau.authservice.domain.model;

public enum RefreshTokenRevokeReason {
    /** Consumed by a successful refresh and replaced by a new token in the same family. */
    ROTATED,
    /** The session was ended by the user. */
    LOGOUT,
    /** A rotated token was presented again; the whole family was revoked. */
    REUSE_DETECTED
}
