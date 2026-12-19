package com.manthau.commentservice.comment.list;

import com.manthau.commentservice.comment.domain.Comment;
import com.manthau.commentservice.reaction.domain.ReactionType;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public record CommentDto(
        UUID id,
        UUID postId,
        UUID authorId,
        UUID parentId,
        String content,
        boolean deleted,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        ReactionType myVote,
        List<CommentDto> replies
) {
    public static CommentDto from(Comment c) {
        return from(c, null);
    }

    public static CommentDto from(Comment c, ReactionType myVote) {
        return new CommentDto(
                c.getId(),
                c.getPostId(),
                c.getAuthorId(),
                c.getParentId(),
                c.isDeleted() ? null : c.getContent(),
                c.isDeleted(),
                c.getCreatedAt(),
                c.getUpdatedAt(),
                c.isDeleted() ? null : myVote,
                new ArrayList<>()
        );
    }
}
