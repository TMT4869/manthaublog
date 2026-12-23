package com.manthau.userservice.feature.profile.internal;

import com.manthau.userservice.feature.profile.UserProfileRepository;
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

    private final UserProfileRepository userProfileRepository;

    public record AuthorDto(UUID id, String username, String displayName, String avatarUrl) {}

    /** Unknown ids are left out of the result. */
    @GetMapping("/api/internal/users/profiles")
    public List<AuthorDto> profiles(@RequestParam List<UUID> ids) {
        return userProfileRepository.findAllById(ids.stream().limit(MAX_IDS).toList()).stream()
                .map(p -> new AuthorDto(p.getId(), p.getUsername(), p.getDisplayName(), p.getAvatarUrl()))
                .toList();
    }
}
