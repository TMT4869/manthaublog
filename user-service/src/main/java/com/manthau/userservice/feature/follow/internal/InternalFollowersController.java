package com.manthau.userservice.feature.follow.internal;

import com.manthau.userservice.feature.follow.FollowRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * Internal (service-to-service, not routed by the gateway) lookups on the follow graph by user id.
 * Cursor paging: pass the previous response's nextCursor as {@code after}; nextCursor == null
 * means the last page. A user without followers / followed authors returns 200 with an empty list.
 */
@RestController
@RequiredArgsConstructor
public class InternalFollowersController {

    static final int MAX_SIZE = 1000;

    private final FollowRepository followRepository;

    public record UserIdsPage(List<String> userIds, String nextCursor) {}

    @GetMapping("/api/internal/users/{id}/followers")
    public UserIdsPage followers(@PathVariable UUID id,
                                 @RequestParam(required = false) UUID after,
                                 @RequestParam(defaultValue = "500") int size) {
        return page(size, limit -> after == null
                ? followRepository.findFirstFollowerIds(id, limit)
                : followRepository.findFollowerIdsAfter(id, after, limit));
    }

    @GetMapping("/api/internal/users/{id}/following")
    public UserIdsPage following(@PathVariable UUID id,
                                 @RequestParam(required = false) UUID after,
                                 @RequestParam(defaultValue = "500") int size) {
        return page(size, limit -> after == null
                ? followRepository.findFirstFollowingIds(id, limit)
                : followRepository.findFollowingIdsAfter(id, after, limit));
    }

    private static UserIdsPage page(int size, Function<PageRequest, List<UUID>> query) {
        int pageSize = Math.clamp(size, 1, MAX_SIZE);
        // Fetch one extra row to know whether another page exists.
        List<UUID> ids = query.apply(PageRequest.of(0, pageSize + 1));
        boolean hasNext = ids.size() > pageSize;
        List<UUID> page = hasNext ? ids.subList(0, pageSize) : ids;
        return new UserIdsPage(page.stream().map(UUID::toString).toList(),
                hasNext ? page.getLast().toString() : null);
    }
}
