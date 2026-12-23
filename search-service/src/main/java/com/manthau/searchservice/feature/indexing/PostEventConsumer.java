package com.manthau.searchservice.feature.indexing;

import com.manthau.searchservice.shared.config.RabbitMQConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/**
 * Every post event triggers a reconcile of that post against post-service's current state
 * (CQRS pull). Reconcile is idempotent, so duplicates, redeliveries after a failure and
 * out-of-order events all converge on the right index state; no "processed" marker is needed.
 * Failures propagate so the listener retries (see spring.rabbitmq.listener.simple.retry).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PostEventConsumer {

    private final PostIndexService indexService;
    private final AuthorNameService authorNames;

    @RabbitListener(queues = RabbitMQConfig.POST_APPROVED_QUEUE)
    public void onPostApproved(Map<String, Object> event) {
        reconcile("post.approved", event);
    }

    @RabbitListener(queues = RabbitMQConfig.POST_REJECTED_QUEUE)
    public void onPostRejected(Map<String, Object> event) {
        reconcile("post.rejected", event);
    }

    @RabbitListener(queues = RabbitMQConfig.POST_ARCHIVED_QUEUE)
    public void onPostArchived(Map<String, Object> event) {
        reconcile("post.archived", event);
    }

    /** Same idea for a renamed author: the event only says whose name to read again. */
    @RabbitListener(queues = RabbitMQConfig.PROFILE_UPDATED_QUEUE)
    public void onProfileUpdated(Map<String, Object> event) {
        authorNames.refresh(UUID.fromString(String.valueOf(event.get("userId"))).toString());
    }

    private void reconcile(String type, Map<String, Object> event) {
        UUID postId = UUID.fromString(String.valueOf(event.get("postId")));
        log.debug("Consuming {} eventId={} postId={}", type, event.get("eventId"), postId);
        indexService.reconcile(postId);
    }
}
