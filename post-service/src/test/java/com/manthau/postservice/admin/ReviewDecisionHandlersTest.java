package com.manthau.postservice.admin;

import com.manthau.postservice.admin.approve.ApprovePostHandler;
import com.manthau.postservice.admin.domain.PostReviewHistory;
import com.manthau.postservice.admin.domain.PostReviewHistoryRepository;
import com.manthau.postservice.admin.domain.ReviewAction;
import com.manthau.postservice.admin.domain.ReviewVersionPolicy;
import com.manthau.postservice.admin.reject.RejectPostHandler;
import com.manthau.postservice.admin.reject.RejectPostRequest;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostCacheEvictor;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.domain.PostStatus;
import com.manthau.postservice.post.event.PostEventOutbox;
import com.manthau.postservice.shared.exception.BadRequestException;
import com.manthau.postservice.shared.exception.ConflictException;
import com.manthau.postservice.shared.exception.NotFoundException;
import com.manthau.postservice.shared.security.UserPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Item 4: only the winner of the conditional UPDATE writes history and the event. */
@ExtendWith(MockitoExtension.class)
class ReviewDecisionHandlersTest {

    @Mock PostRepository postRepository;
    @Mock PostReviewHistoryRepository historyRepository;
    @Mock PostEventOutbox events;
    @Mock PostCacheEvictor cache;

    ApprovePostHandler approve;
    RejectPostHandler reject;

    final UUID postId = UUID.randomUUID();
    final UserPrincipal admin = new UserPrincipal(UUID.randomUUID(), "admin");
    Post post;

    @BeforeEach
    void setUp() {
        approve = new ApprovePostHandler(postRepository, historyRepository, events, cache, new ReviewVersionPolicy(false));
        reject = new RejectPostHandler(postRepository, historyRepository, events, cache, new ReviewVersionPolicy(false));
        post = Post.builder().id(postId).authorId(UUID.randomUUID()).title("T").slug("t")
                .status(PostStatus.published).build();
    }

    @Test
    void approveWinnerWritesHistoryAndEvent() {
        when(postRepository.approveIfPending(eq(postId), eq(7L), eq(admin.userId()), any())).thenReturn(1);
        when(postRepository.findById(postId)).thenReturn(Optional.of(post));

        approve.handle(postId, 7L, admin);

        ArgumentCaptor<PostReviewHistory> history = ArgumentCaptor.forClass(PostReviewHistory.class);
        verify(historyRepository).save(history.capture());
        assertThat(history.getValue().getAction()).isEqualTo(ReviewAction.approve);
        verify(events).approved(post);
        verify(cache).evictAfterCommit(postId);
    }

    @Test
    void approveLoserGetsConflictAndWritesNothing() {
        when(postRepository.approveIfPending(eq(postId), eq(7L), any(), any())).thenReturn(0);
        when(postRepository.existsById(postId)).thenReturn(true);

        assertThatThrownBy(() -> approve.handle(postId, 7L, admin)).isInstanceOf(ConflictException.class);
        verifyNoInteractions(historyRepository, events, cache);
    }

    @Test
    void rejectLoserGetsConflictAndWritesNothing() {
        when(postRepository.rejectIfPending(eq(postId), eq(7L), any(), eq("spam"), any())).thenReturn(0);
        when(postRepository.existsById(postId)).thenReturn(true);

        assertThatThrownBy(() -> reject.handle(postId, new RejectPostRequest("spam", 7L), admin))
                .isInstanceOf(ConflictException.class);
        verifyNoInteractions(historyRepository, events, cache);
    }

    @Test
    void rejectWinnerWritesHistoryWithReasonAndEvent() {
        when(postRepository.rejectIfPending(eq(postId), eq(7L), eq(admin.userId()), eq("spam"), any())).thenReturn(1);
        when(postRepository.findById(postId)).thenReturn(Optional.of(post));

        reject.handle(postId, new RejectPostRequest("spam", 7L), admin);

        ArgumentCaptor<PostReviewHistory> history = ArgumentCaptor.forClass(PostReviewHistory.class);
        verify(historyRepository).save(history.capture());
        assertThat(history.getValue().getReason()).isEqualTo("spam");
        verify(events).rejected(post, "spam");
    }

    @Test
    void missingVersionIsRejectedOnceRequired() {
        approve = new ApprovePostHandler(postRepository, historyRepository, events, cache, new ReviewVersionPolicy(true));

        assertThatThrownBy(() -> approve.handle(postId, null, admin)).isInstanceOf(BadRequestException.class);
        verifyNoInteractions(postRepository, historyRepository, events, cache);
    }

    @Test
    void unknownPostIsNotFound() {
        when(postRepository.approveIfPending(eq(postId), eq(7L), any(), any())).thenReturn(0);
        when(postRepository.existsById(postId)).thenReturn(false);

        assertThatThrownBy(() -> approve.handle(postId, 7L, admin)).isInstanceOf(NotFoundException.class);
    }
}
