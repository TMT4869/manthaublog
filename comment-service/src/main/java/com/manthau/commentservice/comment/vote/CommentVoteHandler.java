package com.manthau.commentservice.comment.vote;

import com.manthau.commentservice.reaction.domain.ReactionId;
import com.manthau.commentservice.reaction.domain.ReactionRepository;
import com.manthau.commentservice.reaction.domain.ReactionType;
import com.manthau.commentservice.reaction.domain.TargetType;
import com.manthau.commentservice.shared.exception.BadRequestException;
import com.manthau.commentservice.shared.exception.NotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class CommentVoteHandler {
    private final ReactionRepository reactionRepository;

    @Transactional
    public void set(UUID commentId, UUID userId, ReactionType type) {
        if (!type.isCommentVote()) {
            throw new BadRequestException("Comment votes must be upvote or downvote");
        }
        if (reactionRepository.setCommentVote(commentId, userId, type.name()) == 0) {
            throw new NotFoundException("Comment not found");
        }
    }

    @Transactional
    public void clear(UUID commentId, UUID userId) {
        reactionRepository.clearCommentVote(
                new ReactionId(userId, commentId, TargetType.comment),
                ReactionType.COMMENT_VOTES
        );
    }
}
