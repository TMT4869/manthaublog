package com.manthau.postservice.post.feed;

import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.list.PostSummaryDto;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class FeedHandler {

    private static final int MAX_SIZE = 100;

    private final FollowingClient followingClient;
    private final PostRepository postRepository;
    private final PlatformTransactionManager transactionManager;

    public Page<PostSummaryDto> handle(UUID viewerId, int page, int size) {
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, MAX_SIZE));
        // Remote call first, outside the transaction: no DB connection is held while waiting for it.
        List<UUID> authors = followingClient.followedBy(viewerId);
        if (authors.isEmpty()) {
            return Page.empty(pageable);
        }
        String authorIds = authors.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
        TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
        readOnly.setReadOnly(true);
        return readOnly.execute(_ ->
                postRepository.findFeedForAuthors(authorIds, pageable).map(PostSummaryDto::from));
    }
}
