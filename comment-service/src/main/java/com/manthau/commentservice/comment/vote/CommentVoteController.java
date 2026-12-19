package com.manthau.commentservice.comment.vote;

import com.manthau.commentservice.reaction.domain.ReactionType;
import com.manthau.commentservice.shared.security.UserPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/comments/{commentId}/vote")
public class CommentVoteController {
    private final CommentVoteHandler handler;

    @PutMapping
    public ResponseEntity<Void> set(@PathVariable UUID commentId, @Valid @RequestBody VoteRequest request) {
        handler.set(commentId, UserPrincipal.currentId(), ReactionType.valueOf(request.type()));
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping
    public ResponseEntity<Void> clear(@PathVariable UUID commentId) {
        handler.clear(commentId, UserPrincipal.currentId());
        return ResponseEntity.noContent().build();
    }

    public record VoteRequest(@NotNull @Pattern(regexp = "upvote|downvote") String type) {}
}
