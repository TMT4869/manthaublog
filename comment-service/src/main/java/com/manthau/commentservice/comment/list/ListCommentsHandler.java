package com.manthau.commentservice.comment.list;

import com.manthau.commentservice.comment.domain.Comment;
import com.manthau.commentservice.comment.domain.CommentRepository;
import com.manthau.commentservice.reaction.domain.ReactionRepository;
import com.manthau.commentservice.reaction.domain.ReactionType;
import com.manthau.commentservice.reaction.domain.TargetType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
@RequiredArgsConstructor
public class ListCommentsHandler {

    private final CommentRepository commentRepository;
    private final ReactionRepository reactionRepository;

    @Transactional(readOnly = true)
    public List<CommentDto> handle(UUID postId, UUID userId) {
        List<Comment> flat = commentRepository.findByPostIdOrderByCreatedAtAsc(postId);
        Map<UUID, ReactionType> viewerVotes = new HashMap<>();
        if (userId != null && !flat.isEmpty()) {
            reactionRepository.findCommentVotes(postId, userId, TargetType.comment, ReactionType.COMMENT_VOTES)
                    .forEach(vote -> viewerVotes.put(vote.getId().getTargetId(), vote.getType()));
        }
        Map<UUID, CommentDto> byId = new LinkedHashMap<>();
        for (Comment c : flat) {
            byId.put(c.getId(), CommentDto.from(c, viewerVotes.get(c.getId())));
        }

        List<CommentDto> roots = new ArrayList<>();
        for (CommentDto dto : byId.values()) {
            if (dto.parentId() == null) {
                roots.add(dto);
            } else {
                CommentDto parent = byId.get(dto.parentId());
                if (parent != null) {
                    parent.replies().add(dto);
                } else {
                    // orphaned reply (parent was hard-deleted) — attach to root level
                    roots.add(dto);
                }
            }
        }
        return roots;
    }
}
