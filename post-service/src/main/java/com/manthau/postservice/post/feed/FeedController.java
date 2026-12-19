package com.manthau.postservice.post.feed;

import com.manthau.postservice.post.list.PostSummaryDto;
import com.manthau.postservice.shared.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class FeedController {

    private final FeedHandler handler;

    /** Posts of the authors the signed-in user follows; who that is comes from the token only. */
    @GetMapping("/api/posts/feed")
    public Page<PostSummaryDto> feed(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return handler.handle(UserPrincipal.current().userId(), page, size);
    }
}
