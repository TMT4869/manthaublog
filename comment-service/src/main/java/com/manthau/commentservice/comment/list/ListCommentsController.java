package com.manthau.commentservice.comment.list;

import com.manthau.commentservice.shared.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class ListCommentsController {

    private final ListCommentsHandler handler;
    private final CommentPageHandler pageHandler;

    /** Root comments only, paged. Chosen by the presence of {@code limit}. */
    @GetMapping(value = "/api/comments", params = "limit")
    public CommentPage roots(@RequestParam UUID postId, @RequestParam int limit,
                             @RequestParam(required = false) String cursor) {
        return pageHandler.roots(postId, UserPrincipal.currentId(), cursor, limit);
    }

    @GetMapping("/api/comments/{id}/replies")
    public CommentPage replies(@PathVariable UUID id, @RequestParam(defaultValue = "20") int limit,
                               @RequestParam(required = false) String cursor) {
        return pageHandler.replies(id, UserPrincipal.currentId(), cursor, limit);
    }

    /**
     * Whole tree in one array, unbounded. Kept for clients that do not page yet; remove it once
     * the frontend sends {@code limit}.
     */
    @GetMapping(value = "/api/comments", params = "!limit")
    public List<CommentDto> list(@RequestParam UUID postId) {
        return handler.handle(postId, UserPrincipal.currentId());
    }
}
