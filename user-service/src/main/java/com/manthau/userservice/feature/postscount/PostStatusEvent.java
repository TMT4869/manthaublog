package com.manthau.userservice.feature.postscount;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/**
 * The fields of post.approved / post.archived this service needs (docs/14-event-contract.md).
 * aggregateVersion is null in events produced before it existed.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PostStatusEvent(String eventId, UUID postId, UUID authorId, Long aggregateVersion) {}
