package com.manthau.userservice.feature.author;

import com.manthau.userservice.shared.exception.UserNotFoundException;
import com.manthau.userservice.shared.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** Public author pages. A reader's or an editor's account answers 404, as if it did not exist. */
@RestController
@RequestMapping("/api/authors")
@RequiredArgsConstructor
public class AuthorController {

    private static final int MAX_SIZE = 100;

    private final AuthorQueries authors;

    @GetMapping
    public AuthorPage list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return authors.list(Math.max(page, 0), Math.clamp(size, 1, MAX_SIZE));
    }

    /** The given accounts, in any order, without those that have no public page. */
    @GetMapping(params = "ids")
    public List<AuthorDto> byIds(@RequestParam List<UUID> ids) {
        return authors.byIds(ids.subList(0, Math.min(ids.size(), MAX_SIZE)));
    }

    @GetMapping("/{username}")
    public AuthorDto get(@PathVariable String username) {
        UserPrincipal viewer = UserPrincipal.current();
        return authors.find(username, viewer != null && viewer.isAdmin())
                .orElseThrow(() -> new UserNotFoundException(username));
    }
}
