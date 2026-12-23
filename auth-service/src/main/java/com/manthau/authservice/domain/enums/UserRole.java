package com.manthau.authservice.domain.enums;

import java.util.List;

/** Self-registration always gives READER; only an administrator grants the other roles. */
public enum UserRole {
    READER("library"),
    AUTHOR("library", "write"),
    EDITOR("library", "review"),
    ADMIN("library", "write", "review", "admin");

    private final List<String> capabilities;

    UserRole(String... capabilities) {
        this.capabilities = List.of(capabilities);
    }

    public List<String> capabilities() {
        return capabilities;
    }
}
