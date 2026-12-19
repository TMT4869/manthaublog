package com.manthau.userservice.feature.postscount;

import java.util.UUID;

/** Publication state of a post as of one version of it (same shape as post-service's internal API). */
public record PostPublication(UUID postId, UUID authorId, boolean published, long version) {}
