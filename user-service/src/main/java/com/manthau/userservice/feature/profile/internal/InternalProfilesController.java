package com.manthau.userservice.feature.profile.internal;

import com.manthau.userservice.feature.author.AuthorQueries;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Public fields of several profiles at once, for services that list content by many authors. */
@RestController
@RequiredArgsConstructor
public class InternalProfilesController {

    private static final int MAX_IDS = 100;

    private final AuthorQueries authors;

    /** Unknown ids are left out of the result. */
    @GetMapping("/api/internal/users/profiles")
    public List<AuthorQueries.PostAuthor> profiles(@RequestParam List<UUID> ids) {
        return authors.postAuthors(ids.stream().limit(MAX_IDS).toList());
    }
}
