package com.manthau.postservice.post.event;

import com.manthau.postservice.post.domain.PostCacheEvictor;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.shared.config.RabbitMQConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Copies the cumulative total from analytics into posts.view_count, and nothing else. */
@Component
@RequiredArgsConstructor
@Slf4j
public class ViewCountUpdatedConsumer {

    private final PostRepository postRepository;
    private final PostCacheEvictor cache;

    @RabbitListener(queues = RabbitMQConfig.VIEW_COUNT_UPDATED_QUEUE)
    @Transactional
    public void consume(ViewCountUpdatedEvent event) {
        if (postRepository.raiseViewCount(event.postId(), event.viewCount()) == 0) {
            log.debug("Ignored view_count {} for post {} (not higher, or unknown post)",
                    event.viewCount(), event.postId());
            return;
        }
        cache.evictAfterCommit(event.postId());
    }
}
