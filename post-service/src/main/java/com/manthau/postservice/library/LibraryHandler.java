package com.manthau.postservice.library;

import com.manthau.postservice.library.LibraryRepository.Shelf;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.list.PostSummaryDto;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
class LibraryHandler {

    /** Also the most posts whose authors can be looked up in one call. */
    private static final int MAX_LIMIT = 100;

    private final LibraryRepository library;
    private final PostRepository posts;

    /** One snapshot for both queries, so a post archived in between is not shown. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LibraryPage page(Shelf shelf, UUID userId, String cursor, int limit) {
        int size = Math.clamp(limit, 1, MAX_LIMIT);
        LibraryCursor after = cursor == null ? null : LibraryCursor.parse(cursor);
        List<LibraryCursor> found = library.page(shelf, userId, after, size + 1);
        boolean hasNext = found.size() > size;
        List<LibraryCursor> entries = hasNext ? found.subList(0, size) : found;

        Map<UUID, Post> byId = posts.findAllById(entries.stream().map(LibraryCursor::postId).toList()).stream()
                .collect(Collectors.toMap(Post::getId, Function.identity()));
        List<LibraryItem> items = entries.stream()
                .map(entry -> new LibraryItem(PostSummaryDto.from(byId.get(entry.postId())), entry.at()))
                .toList();
        return new LibraryPage(items, hasNext ? entries.getLast().toString() : null);
    }
}
