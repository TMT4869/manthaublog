package com.manthau.authservice.adapter.in.web;

import com.manthau.authservice.adapter.out.persistence.jpa.UserJpaRepository;
import com.manthau.authservice.domain.enums.UserRole;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

/**
 * Service-to-service endpoints. Not routed by the API gateway (it only forwards /auth/**).
 * auth-service owns roles, so it is the source for "who reviews posts" (editors and administrators).
 */
@RestController
@RequiredArgsConstructor
public class InternalUserController {

    private final UserJpaRepository userRepository;

    public record UserIdsResponse(List<String> userIds) {}

    @GetMapping("/internal/users/admins")
    public UserIdsResponse admins() {
        List<String> ids = userRepository.findIdsByRoleIn(EnumSet.of(UserRole.EDITOR, UserRole.ADMIN))
                .stream().map(UUID::toString).toList();
        return new UserIdsResponse(ids);
    }
}
