package com.manthau.postservice.post.internal;

import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.domain.PublicationState;
import com.manthau.postservice.shared.exception.NotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Internal: current publication state and version of posts, whatever their status. Lets a consumer
 * initialise or reconcile its own copy, and resolve old events that carry no version.
 */
@RestController
@RequiredArgsConstructor
public class PublicationStateController {

    private static final int MAX_SIZE = 1000;

    private final PostRepository postRepository;

    public record PublicationStatePage(List<PublicationState> items, UUID nextCursor) {}

    @GetMapping("/api/internal/posts/{id}/publication-state")
    public PublicationState one(@PathVariable UUID id) {
        return postRepository.findState(id).orElseThrow(() -> new NotFoundException("Post not found"));
    }

    @GetMapping("/api/internal/posts/publication-states")
    public PublicationStatePage page(@RequestParam(required = false) UUID after,
                                     @RequestParam(defaultValue = "500") int size) {
        int pageSize = Math.clamp(size, 1, MAX_SIZE);
        PageRequest limit = PageRequest.of(0, pageSize + 1);
        List<PublicationState> states = after == null
                ? postRepository.findFirstStates(limit)
                : postRepository.findStatesAfter(after, limit);
        boolean hasNext = states.size() > pageSize;
        List<PublicationState> page = hasNext ? states.subList(0, pageSize) : states;
        return new PublicationStatePage(page, hasNext ? page.getLast().postId() : null);
    }
}
