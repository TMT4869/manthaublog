package com.manthau.postservice.post.event;

import com.manthau.postservice.shared.config.RabbitMQConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/**
 * Direct (non-outbox) publishing for high-volume, loss-tolerant events.
 * Domain events (submitted/approved/rejected/archived) go through {@link PostEventOutbox}.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PostEventPublisher {

    private final RabbitTemplate rabbitTemplate;

    public void publishViewTracked(PostViewEvent event) {
        rabbitTemplate.convertAndSend(RabbitMQConfig.POST_VIEW_TRACKED, RabbitMQConfig.POST_VIEW_TRACKED, event);
        log.debug("Published post.view.tracked for post {}", event.postId());
    }
}
