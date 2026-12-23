package com.manthau.postservice.post.decorate;

import java.util.UUID;

/** Public author fields, owned by user-service. */
public record PostAuthorDto(UUID id, String username, String displayName, String avatarUrl) {}
