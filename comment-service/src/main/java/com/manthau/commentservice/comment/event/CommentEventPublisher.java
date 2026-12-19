package com.manthau.commentservice.comment.event;

import com.manthau.commentservice.comment.domain.Comment;
import com.manthau.commentservice.shared.config.RabbitMQConfig;
import com.manthau.commentservice.shared.outbox.OutboxWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class CommentEventPublisher {

    private final OutboxWriter outbox;

    /**
     * comment.created (docs/14-event-contract.md), stored in the comment's own transaction.
     * parentAuthorId is included so notification-service can notify the replied-to author
     * without another lookup.
     */
    public void publishCommentCreated(Comment comment, UUID parentAuthorId) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("commentId", comment.getId().toString());
        fields.put("postId", comment.getPostId().toString());
        fields.put("authorId", comment.getAuthorId().toString());
        fields.put("parentId", comment.getParentId() != null ? comment.getParentId().toString() : "");
        fields.put("parentAuthorId", parentAuthorId != null ? parentAuthorId.toString() : "");
        outbox.append("comment", comment.getId(), RabbitMQConfig.COMMENT_CREATED, fields);
    }
}
