package com.manthau.userservice.feature.postscount;

import com.manthau.userservice.feature.profile.UserProfileRepository;
import com.manthau.userservice.shared.cache.CacheService;
import com.manthau.userservice.shared.config.RabbitMQConfig;
import com.manthau.userservice.shared.idempotency.ProcessedEvents;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/** post.approved / post.archived arrive on two queues, so in any order and possibly more than once. */
@Component
@RequiredArgsConstructor
public class PostEventConsumer {

    private final PostsCountService postsCount;
    private final PostPublicationClient postClient;
    private final UserProfileRepository userProfileRepository;
    private final CacheService cacheService;

    @RabbitListener(queues = RabbitMQConfig.POST_APPROVED_QUEUE)
    public void onPostApproved(PostStatusEvent event) {
        apply("post.approved", event, true);
    }

    @RabbitListener(queues = RabbitMQConfig.POST_ARCHIVED_QUEUE)
    public void onPostArchived(PostStatusEvent event) {
        apply("post.archived", event, false);
    }

    private void apply(String type, PostStatusEvent event, boolean published) {
        // An event without a version cannot be ordered: apply the post's current state instead.
        PostPublication state = event.aggregateVersion() != null
                ? new PostPublication(event.postId(), event.authorId(), published, event.aggregateVersion())
                : postClient.get(event.postId());
        postsCount.apply(ProcessedEvents.eventKey(event.eventId(), type, event.postId()), state);
        // After commit, and for duplicates too: the first attempt may have died before evicting.
        userProfileRepository.findById(state.authorId())
                .ifPresent(p -> cacheService.evictProfile(p.getUsername()));
    }
}
