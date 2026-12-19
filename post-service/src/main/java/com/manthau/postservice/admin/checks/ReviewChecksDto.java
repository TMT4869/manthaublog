package com.manthau.postservice.admin.checks;

import java.util.List;
import java.util.UUID;

/** {@code version} is the post version the checks were computed for. */
public record ReviewChecksDto(UUID postId, long version, List<ReviewCheck> checks) {
}
