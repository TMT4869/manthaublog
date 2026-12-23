package com.manthau.postservice.post.event;

import java.time.Instant;
import java.util.UUID;

/**
 * post.view.tracked payload. viewerId is null for guests; ipHash is set for guests only.
 * occurredAt is when the post was opened, so a view that waits in a queue still counts on its own day.
 */
public record PostViewEvent(UUID eventId, UUID postId, UUID authorId, UUID viewerId, String ipHash, String referrer,
                            Instant occurredAt) {}
