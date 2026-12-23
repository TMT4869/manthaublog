package com.manthau.searchservice.feature.indexing;

public record AuthorProfileDto(
        String id,
        String username,
        String displayName,
        String nameTag,
        String fullDisplayName
) {}
