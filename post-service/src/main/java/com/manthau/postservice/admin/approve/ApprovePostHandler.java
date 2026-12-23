package com.manthau.postservice.admin.approve;

import com.manthau.postservice.admin.domain.PostReviewHistory;
import com.manthau.postservice.admin.domain.PostReviewHistoryRepository;
import com.manthau.postservice.admin.domain.ReviewAction;
import com.manthau.postservice.admin.domain.ReviewVersionPolicy;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostCacheEvictor;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.event.PostEventOutbox;
import com.manthau.postservice.shared.exception.ConflictException;
import com.manthau.postservice.shared.exception.ForbiddenException;
import com.manthau.postservice.shared.exception.NotFoundException;
import com.manthau.postservice.shared.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ApprovePostHandler {

    private final PostRepository postRepository;
    private final PostReviewHistoryRepository historyRepository;
    private final PostEventOutbox events;
    private final PostCacheEvictor cache;
    private final ReviewVersionPolicy versionPolicy;

    /**
     * Only the request whose conditional UPDATE wins writes history and the post.approved event
     * (same transaction). A concurrent approve/reject that loses gets 409.
     */
    @Transactional
    public void handle(UUID postId, Long version, UserPrincipal admin) {
        versionPolicy.check(postId, version);
        int updated = postRepository.approveIfPending(postId, version, admin.userId(), Instant.now());
        if (updated == 0) {
            if (!postRepository.existsById(postId)) throw new NotFoundException("Post not found");
            throw new ConflictException("Post is not pending review, or it changed since the reviewed version");
        }
        Post post = postRepository.findById(postId).orElseThrow();
        if (!admin.isAdmin() && post.getAuthorId().equals(admin.userId())) {
            throw new ForbiddenException("Editors cannot review their own post"); // rolls the decision back
        }

        historyRepository.save(PostReviewHistory.builder()
                .postId(postId)
                .adminId(admin.userId())
                .action(ReviewAction.approve)
                .build());
        events.approved(post);
        cache.evictAfterCommit(postId);
    }
}
