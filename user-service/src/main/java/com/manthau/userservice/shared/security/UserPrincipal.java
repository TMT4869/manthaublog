package com.manthau.userservice.shared.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.UUID;

public record UserPrincipal(UUID userId, String role) {

    public static UserPrincipal current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof UserPrincipal p) {
            return p;
        }
        return null;
    }

    public static UUID currentId() {
        UserPrincipal p = current();
        return p != null ? p.userId() : null;
    }

    /** May write posts, and so has an author page. */
    public boolean canWrite() {
        return isAdmin() || "AUTHOR".equals(role);
    }

    public boolean isAdmin() {
        return "ADMIN".equals(role);
    }
}
