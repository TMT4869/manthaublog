package com.manthau.userservice.feature.author;

import java.time.LocalDateTime;
import java.util.UUID;

/** Everything the public author page shows. Nothing else about an account is public. */
public record AuthorDto(
        UUID id,
        String username,
        String displayName,
        String bio,
        String avatarUrl,
        String website,
        String location,
        int postsCount,
        LocalDateTime createdAt,
        boolean banned // only administrators get to see a banned author
) {}
