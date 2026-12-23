package com.manthau.authservice.application.usecase;

import com.manthau.authservice.application.port.out.OutboxEventPort;
import com.manthau.authservice.domain.enums.UserRole;
import com.manthau.authservice.domain.model.OutboxEvent;
import com.manthau.authservice.domain.model.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

/** Writes user events to the outbox, in the caller's transaction. */
@Component
@RequiredArgsConstructor
class UserEvents {

    private final OutboxEventPort outbox;
    private final ObjectMapper objectMapper;

    void registered(User user, String displayName) {
        save("user.registered", user.getId(), Map.of(
                "userId", user.getId().toString(),
                "username", user.getUsername(),
                "email", user.getEmail(),
                "displayName", displayName));
    }

    void roleChanged(UUID userId, UserRole role, long version) {
        save("user.role.changed", userId, Map.of(
                "userId", userId.toString(),
                "role", role.name(),
                "aggregateVersion", version));
    }

    private void save(String type, UUID userId, Map<String, Object> payload) {
        outbox.save(OutboxEvent.builder()
                .aggregateType("user")
                .aggregateId(userId)
                .eventType(type)
                .payload(objectMapper.writeValueAsString(payload))
                .createdAt(LocalDateTime.now(ZoneOffset.UTC))
                .build());
    }
}
