package com.manthau.commentservice.comment.list;

import com.manthau.commentservice.comment.domain.Comment;
import com.manthau.commentservice.reaction.domain.ReactionType;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/** One page, oldest first. nextCursor == null means there is nothing more. */
public record CommentPage(List<Item> items, String nextCursor) {

    /**
     * Like {@link CommentDto}, but replies are only counted; load them with
     * GET /api/comments/{id}/replies. A deleted comment stays, without content, above its replies.
     */
    public record Item(
            UUID id,
            UUID postId,
            UUID authorId,
            UUID parentId,
            String content,
            boolean deleted,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            ReactionType myVote,
            long replyCount
    ) {
        static Item from(Comment c, ReactionType myVote, long replyCount) {
            return new Item(c.getId(), c.getPostId(), c.getAuthorId(), c.getParentId(),
                    c.isDeleted() ? null : c.getContent(), c.isDeleted(),
                    c.getCreatedAt(), c.getUpdatedAt(),
                    c.isDeleted() ? null : myVote, replyCount);
        }
    }
}
