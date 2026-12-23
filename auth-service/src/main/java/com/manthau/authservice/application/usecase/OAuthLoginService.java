package com.manthau.authservice.application.usecase;

import com.manthau.authservice.application.port.out.UserPort;
import com.manthau.authservice.domain.enums.AuthProvider;
import com.manthau.authservice.domain.model.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Locale;

/** Finds the account of a Google/GitHub user, or registers it as a READER on the first sign-in. */
@Service
@RequiredArgsConstructor
public class OAuthLoginService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserPort users;
    private final UserEvents events;
    private final RoleService roles;

    @Transactional
    public User login(AuthProvider provider, String providerId, String email, String displayName) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        User user = users.findByProviderAndProviderId(provider, providerId)
                .or(() -> users.findByEmail(normalized))
                .orElseGet(() -> register(provider, providerId, normalized, displayName));
        return roles.promoteBootstrapAdmin(user);
    }

    private User register(AuthProvider provider, String providerId, String email, String displayName) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        User user = users.save(User.builder()
                .username(freeUsername(email))
                .email(email)
                .provider(provider)
                .providerId(providerId)
                .verified(true)
                .createdAt(now)
                .updatedAt(now)
                .build());
        // user-service creates the profile from this event, as for an email registration.
        events.registered(user, displayName == null || displayName.isBlank() ? user.getUsername() : displayName.trim());
        return user;
    }

    /** From the part before "@", within the rules of RegisterRequest: 3-50 letters, digits, underscores. */
    private String freeUsername(String email) {
        String base = email.substring(0, email.indexOf('@')).replaceAll("[^a-z0-9_]", "_");
        base = base.substring(0, Math.min(base.length(), 40));
        String username = base;
        while (username.length() < 3 || users.existsByUsername(username)) {
            username = base + "_" + RANDOM.nextInt(1000, 1_000_000);
        }
        return username;
    }
}
