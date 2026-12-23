package com.manthau.authservice.adapter.in.web;

import com.manthau.authservice.application.exception.ApplicationException;
import com.manthau.authservice.application.port.out.UserPort;
import com.manthau.authservice.domain.enums.UserRole;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
public class MeController {

    private final UserPort users;

    public record Me(UUID id, String username, UserRole role, List<String> capabilities) {}

    /** The account behind the token, with the role it has now. */
    @GetMapping("/api/me")
    Me me(@AuthenticationPrincipal String userId) {
        return users.findById(UUID.fromString(userId))
                .map(u -> new Me(u.getId(), u.getUsername(), u.getRole(), u.getRole().capabilities()))
                .orElseThrow(() -> ApplicationException.unauthorized("Account no longer exists"));
    }
}
