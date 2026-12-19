package com.manthau.postservice.admin.domain;

import com.manthau.postservice.shared.exception.BadRequestException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Transition switch for clients that do not send the reviewed version yet. While
 * app.moderation.require-version is false such a decision is only checked against the status;
 * turn it on once every admin client sends the version.
 */
@Component
@Slf4j
public class ReviewVersionPolicy {

    private final boolean required;

    public ReviewVersionPolicy(@Value("${app.moderation.require-version:false}") boolean required) {
        this.required = required;
    }

    public void check(UUID postId, Long version) {
        if (version != null) return;
        if (required) throw new BadRequestException("version is required: send the version of the post you reviewed");
        log.warn("Review decision on post {} without version; only the status is checked", postId);
    }
}
