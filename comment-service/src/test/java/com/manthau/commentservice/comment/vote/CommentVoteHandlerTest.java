package com.manthau.commentservice.comment.vote;

import com.manthau.commentservice.comment.domain.Comment;
import com.manthau.commentservice.comment.domain.CommentRepository;
import com.manthau.commentservice.comment.list.CommentDto;
import com.manthau.commentservice.comment.list.ListCommentsHandler;
import com.manthau.commentservice.reaction.domain.Reaction;
import com.manthau.commentservice.reaction.domain.ReactionId;
import com.manthau.commentservice.reaction.domain.ReactionRepository;
import com.manthau.commentservice.reaction.domain.ReactionType;
import com.manthau.commentservice.reaction.domain.TargetType;
import com.manthau.commentservice.shared.exception.BadRequestException;
import com.manthau.commentservice.shared.exception.NotFoundException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CommentVoteHandlerTest {
    private final UUID userId = UUID.randomUUID();
    private final UUID commentId = UUID.randomUUID();
    private final ReactionRepository reactions = mock(ReactionRepository.class);
    private final CommentVoteHandler handler = new CommentVoteHandler(reactions);

    @Test
    void usesOneUpsertPerVoteAndClearsOnlyCommentVotes() {
        when(reactions.setCommentVote(commentId, userId, "upvote")).thenReturn(1);
        when(reactions.setCommentVote(commentId, userId, "downvote")).thenReturn(1);

        handler.set(commentId, userId, ReactionType.upvote);
        handler.set(commentId, userId, ReactionType.downvote);
        handler.clear(commentId, userId);

        verify(reactions).setCommentVote(commentId, userId, "upvote");
        verify(reactions).setCommentVote(commentId, userId, "downvote");
        verify(reactions).clearCommentVote(
                new ReactionId(userId, commentId, TargetType.comment), ReactionType.COMMENT_VOTES);
    }

    @Test
    void rejectsLegacyReactionTypesForVotes() {
        assertThatThrownBy(() -> handler.set(commentId, userId, ReactionType.like))
                .isInstanceOf(BadRequestException.class);
        verifyNoInteractions(reactions);
    }

    @Test
    void rejectsVotesWhenTheCommentDoesNotExistOrIsDeleted() {
        when(reactions.setCommentVote(commentId, userId, "upvote")).thenReturn(0);
        assertThatThrownBy(() -> handler.set(commentId, userId, ReactionType.upvote))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void putsOnlyTheViewersVoteOnTheMatchingReply() {
        UUID postId = UUID.randomUUID();
        UUID replyId = UUID.randomUUID();
        var repo = mock(CommentRepository.class);
        var list = new ListCommentsHandler(repo, reactions);
        var root = Comment.builder().id(commentId).postId(postId).content("Root").build();
        var reply = Comment.builder().id(replyId).postId(postId).parentId(commentId).content("Reply").build();
        when(repo.findByPostIdOrderByCreatedAtAsc(postId)).thenReturn(List.of(root, reply));
        when(reactions.findCommentVotes(postId, userId, TargetType.comment, ReactionType.COMMENT_VOTES))
                .thenReturn(List.of(Reaction.builder()
                        .id(new ReactionId(userId, replyId, TargetType.comment))
                        .type(ReactionType.downvote)
                        .build()));

        CommentDto entry = list.handle(postId, userId).getFirst();
        assertThat(entry.myVote()).isNull();
        assertThat(entry.replies()).extracting(CommentDto::myVote).containsExactly(ReactionType.downvote);
    }

    @Test
    void doesNotLookUpAnAnonymousViewersVotes() {
        UUID postId = UUID.randomUUID();
        var repo = mock(CommentRepository.class);
        var root = Comment.builder().id(commentId).postId(postId).content("Root").build();
        when(repo.findByPostIdOrderByCreatedAtAsc(postId)).thenReturn(List.of(root));

        assertThat(new ListCommentsHandler(repo, reactions).handle(postId, null))
                .extracting(CommentDto::myVote).containsExactly((ReactionType) null);
        verifyNoInteractions(reactions);
    }
}
