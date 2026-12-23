package com.manthau.postservice.post.mine;

import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.domain.PostStatus;
import com.manthau.postservice.post.list.PostSummaryDto;
import com.manthau.postservice.shared.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class MyPostsController {

    private static final int MAX_SIZE = 100;

    private final PostRepository postRepository;

    /** The signed-in author's posts in every state except archived, last changed first. */
    @GetMapping("/api/posts/mine")
    @Transactional(readOnly = true)
    public Page<PostSummaryDto> mine(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, MAX_SIZE),
                Sort.by(Sort.Direction.DESC, "updatedAt"));
        return postRepository
                .findByAuthorIdAndStatusNot(UserPrincipal.current().userId(), PostStatus.archived, pageable)
                .map(PostSummaryDto::from);
    }
}
