package com.manthau.userservice.feature.role;

import com.manthau.userservice.shared.config.RabbitMQConfig;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Keeps a copy of each account's role, to know whose profile is a public author page. */
@Component
@RequiredArgsConstructor
public class RoleChangedConsumer {

    private final JdbcTemplate jdbc;

    public record RoleChangedEvent(UUID userId, String role, long aggregateVersion) {}

    /** Safe to repeat and to receive out of order: only a newer version is written. */
    @RabbitListener(queues = RabbitMQConfig.USER_ROLE_CHANGED_QUEUE)
    public void handle(RoleChangedEvent event) {
        jdbc.update("""
                INSERT INTO account_roles (user_id, role, version) VALUES (?, ?, ?)
                ON CONFLICT (user_id) DO UPDATE
                SET role = excluded.role, version = excluded.version, updated_at = now()
                WHERE account_roles.version < excluded.version
                """, event.userId(), event.role(), event.aggregateVersion());
    }
}
