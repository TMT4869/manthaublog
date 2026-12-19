package com.manthau.postservice.post.archive;

import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostCacheEvictor;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.domain.PostStatus;
import com.manthau.postservice.post.event.PostEventOutbox;
import com.manthau.postservice.shared.exception.BadRequestException;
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
public class ArchivePostHandler {

    private final PostRepository postRepository;
    private final PostEventOutbox events;
    private final PostCacheEvictor cache;

    @Transactional
    public void handle(UUID postId, UserPrincipal user) {
        Post current = postRepository.findById(postId)
                .orElseThrow(() -> new NotFoundException("Post not found"));
        if (!current.getAuthorId().equals(user.userId())) {
            throw new ForbiddenException("Not the post owner");
        }
        if (current.getStatus() != PostStatus.published) {
            throw new BadRequestException("Only published posts can be archived");
        }

        if (postRepository.archiveIfPublished(postId, user.userId(), Instant.now()) == 0) {
            throw new ConflictException("Post status changed concurrently");
        }
        Post post = postRepository.findById(postId).orElseThrow();
        events.archived(post);
        cache.evictAfterCommit(postId);
    }
}
