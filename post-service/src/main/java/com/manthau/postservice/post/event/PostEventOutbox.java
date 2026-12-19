package com.manthau.postservice.post.event;

import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.shared.config.RabbitMQConfig;
import com.manthau.postservice.shared.outbox.OutboxWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Builds post domain events per docs/14-event-contract.md and appends them to the outbox
 * in the caller's transaction.
 */
@Component
@RequiredArgsConstructor
public class PostEventOutbox {

    private static final String AGGREGATE = "post";

    private final OutboxWriter outbox;

    public void submitted(Post post) {
        outbox.append(AGGREGATE, post.getId(), RabbitMQConfig.POST_SUBMITTED, base(post));
    }

    public void approved(Post post) {
        Map<String, Object> fields = base(post);
        fields.put("language", post.getLanguage());
        outbox.append(AGGREGATE, post.getId(), RabbitMQConfig.POST_APPROVED, fields);
    }

    public void rejected(Post post, String reason) {
        Map<String, Object> fields = base(post);
        fields.put("reason", reason);
        outbox.append(AGGREGATE, post.getId(), RabbitMQConfig.POST_REJECTED, fields);
    }

    public void archived(Post post) {
        outbox.append(AGGREGATE, post.getId(), RabbitMQConfig.POST_ARCHIVED, base(post));
    }

    private static Map<String, Object> base(Post post) {
        Map<String, Object> fields = new LinkedHashMap<>();
        // Schema version of this message, unrelated to the version of the post itself.
        fields.put("eventVersion", 2);
        // Version of the post right after this transition; consumers use it to drop stale events.
        fields.put("aggregateId", post.getId().toString());
        fields.put("aggregateVersion", post.getVersion());
        fields.put("postId", post.getId().toString());
        fields.put("authorId", post.getAuthorId().toString());
        fields.put("title", post.getTitle());
        fields.put("slug", post.getSlug());
        return fields;
    }
}
