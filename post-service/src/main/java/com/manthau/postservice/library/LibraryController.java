package com.manthau.postservice.library;

import com.manthau.postservice.library.LibraryRepository.Shelf;
import com.manthau.postservice.shared.exception.NotFoundException;
import com.manthau.postservice.shared.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** The signed-in reader's saved posts and reading history. The reader always comes from the token. */
@RestController
@RequestMapping("/api/me")
@RequiredArgsConstructor
public class LibraryController {

    private final LibraryHandler handler;
    private final LibraryRepository library;

    public record BookmarkState(boolean saved) {}

    @GetMapping("/bookmarks")
    public LibraryPage bookmarks(@RequestParam(required = false) String cursor,
                                 @RequestParam(defaultValue = "20") int limit) {
        return handler.page(Shelf.BOOKMARKS, UserPrincipal.currentId(), cursor, limit);
    }

    /** Kept apart from the post itself, whose response is cached for everyone. */
    @GetMapping("/bookmarks/{postId}")
    public BookmarkState bookmark(@PathVariable UUID postId) {
        return new BookmarkState(library.isSaved(UserPrincipal.currentId(), postId));
    }

    @PutMapping("/bookmarks/{postId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void save(@PathVariable UUID postId) {
        if (!library.save(UserPrincipal.currentId(), postId)) throw new NotFoundException("Post not found");
    }

    @DeleteMapping("/bookmarks/{postId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unsave(@PathVariable UUID postId) {
        library.unsave(UserPrincipal.currentId(), postId);
    }

    @GetMapping("/history")
    public LibraryPage history(@RequestParam(required = false) String cursor,
                               @RequestParam(defaultValue = "20") int limit) {
        return handler.page(Shelf.HISTORY, UserPrincipal.currentId(), cursor, limit);
    }

    @PutMapping("/history/{postId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void recordRead(@PathVariable UUID postId) {
        if (!library.recordRead(UserPrincipal.currentId(), postId)) throw new NotFoundException("Post not found");
    }

    @DeleteMapping("/history")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void clearHistory() {
        library.clearHistory(UserPrincipal.currentId());
    }
}
