package com.manthau.authservice.adapter.out.persistence;

import com.manthau.authservice.application.port.out.AccessTokenPort;
import com.manthau.authservice.application.port.out.RolePort;
import com.manthau.authservice.domain.enums.UserRole;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class RoleAdapter implements RolePort {

    /** Read by the API gateway (middleware/jwt.go): the only role accepted for this user. */
    static final String CURRENT_ROLE_KEY = "auth:role:";

    private final EntityManager entityManager;
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final AccessTokenPort accessTokens;

    @Override
    public Set<UUID> lockAdmins() {
        return new LinkedHashSet<>(jdbc.queryForList(
                "SELECT id FROM users_auth WHERE role = 'ADMIN' ORDER BY id FOR UPDATE", UUID.class));
    }

    @Override
    public OptionalLong changeRole(UUID userId, UserRole from, UserRole to, UUID changedBy) {
        entityManager.flush(); // the account may have been created in this transaction
        int updated = jdbc.update("UPDATE users_auth SET role = ?, updated_at = now() AT TIME ZONE 'UTC' WHERE id = ? AND role = ?",
                to.name(), userId, from.name());
        if (updated == 0) return OptionalLong.empty();
        Long id = jdbc.queryForObject("""
                INSERT INTO role_changes (user_id, changed_by, old_role, new_role) VALUES (?, ?, ?, ?) RETURNING id
                """, Long.class, userId, changedBy, from.name(), to.name());
        return OptionalLong.of(id);
    }

    @Override
    public void revokeOtherRoles(UUID userId, UserRole from, UserRole to) {
        // Registered first: a timeout may still have written the key.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) setCurrentRole(userId, from);
            }
        });
        setCurrentRole(userId, to);
    }

    private void setCurrentRole(UUID userId, UserRole role) {
        // Once every token issued before the change has expired, the key is no longer needed.
        redis.opsForValue().set(CURRENT_ROLE_KEY + userId, role.name(),
                Duration.ofSeconds(accessTokens.expiresInSeconds() + 60));
    }
}
