package com.manthau.postservice.post.event;

import java.util.UUID;

/** post.view.tracked payload. viewerId is null for guests; ipHash is set for guests only. */
public record PostViewEvent(UUID postId, UUID viewerId, String ipHash, String referrer) {}
