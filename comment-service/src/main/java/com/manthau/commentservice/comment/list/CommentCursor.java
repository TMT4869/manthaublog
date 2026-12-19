package com.manthau.commentservice.comment.list;

import com.manthau.commentservice.comment.domain.Comment;
import com.manthau.commentservice.shared.exception.BadRequestException;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.UUID;

/** Position after the last returned comment; opaque to clients. */
record CommentCursor(LocalDateTime createdAt, UUID id) {

    /** Sorts before every comment. */
    static final CommentCursor START = new CommentCursor(LocalDateTime.of(1970, 1, 1, 0, 0), new UUID(0, 0));

    static CommentCursor of(Comment c) {
        return new CommentCursor(c.getCreatedAt(), c.getId());
    }

    static CommentCursor decode(String value) {
        if (value == null || value.isBlank()) return START;
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\\|", 2);
            return new CommentCursor(LocalDateTime.parse(parts[0]), UUID.fromString(parts[1]));
        } catch (RuntimeException e) {
            throw new BadRequestException("Invalid cursor");
        }
    }

    String encode() {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((createdAt + "|" + id).getBytes(StandardCharsets.UTF_8));
    }
}
