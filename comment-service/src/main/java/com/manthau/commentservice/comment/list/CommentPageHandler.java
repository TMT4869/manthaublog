package com.manthau.commentservice.comment.list;

import com.manthau.commentservice.comment.domain.Comment;
import com.manthau.commentservice.comment.domain.CommentRepository;
import com.manthau.commentservice.reaction.domain.ReactionRepository;
import com.manthau.commentservice.reaction.domain.ReactionType;
import com.manthau.commentservice.reaction.domain.TargetType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Keyset pages of comments: the queries touch only the rows of the requested page. */
@Service
@RequiredArgsConstructor
public class CommentPageHandler {

    static final int MAX_LIMIT = 100;

    private final CommentRepository commentRepository;
    private final ReactionRepository reactionRepository;

    @Transactional(readOnly = true)
    public CommentPage roots(UUID postId, UUID viewerId, String cursor, int limit) {
        CommentCursor after = CommentCursor.decode(cursor);
        int size = Math.clamp(limit, 1, MAX_LIMIT);
        return page(commentRepository.findRootsAfter(postId, after.createdAt(), after.id(), size + 1), size, viewerId);
    }

    @Transactional(readOnly = true)
    public CommentPage replies(UUID parentId, UUID viewerId, String cursor, int limit) {
        CommentCursor after = CommentCursor.decode(cursor);
        int size = Math.clamp(limit, 1, MAX_LIMIT);
        return page(commentRepository.findRepliesAfter(parentId, after.createdAt(), after.id(), size + 1), size, viewerId);
    }

    /** {@code found} holds one extra row when another page exists. */
    private CommentPage page(List<Comment> found, int size, UUID viewerId) {
        boolean hasNext = found.size() > size;
        List<Comment> comments = hasNext ? found.subList(0, size) : found;
        if (comments.isEmpty()) return new CommentPage(List.of(), null);

        List<UUID> ids = comments.stream().map(Comment::getId).toList();
        Map<UUID, Long> replyCounts = commentRepository.countReplies(ids).stream()
                .collect(Collectors.toMap(CommentRepository.ReplyCount::getParentId, CommentRepository.ReplyCount::getTotal));
        Map<UUID, ReactionType> votes = new HashMap<>();
        if (viewerId != null) {
            reactionRepository.findVotesOn(ids, viewerId, TargetType.comment, ReactionType.COMMENT_VOTES)
                    .forEach(v -> votes.put(v.getId().getTargetId(), v.getType()));
        }
        return new CommentPage(
                comments.stream()
                        .map(c -> CommentPage.Item.from(c, votes.get(c.getId()), replyCounts.getOrDefault(c.getId(), 0L)))
                        .toList(),
                hasNext ? CommentCursor.of(comments.getLast()).encode() : null);
    }
}
