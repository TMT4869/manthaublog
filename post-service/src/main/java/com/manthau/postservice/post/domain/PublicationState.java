package com.manthau.postservice.post.domain;

import java.util.UUID;

/** What other services may mirror about a post: is it public, and as of which version. */
public record PublicationState(UUID postId, UUID authorId, boolean published, long version) {
    public PublicationState(UUID postId, UUID authorId, PostStatus status, Long version) {
        this(postId, authorId, status == PostStatus.published, version);
    }
}
