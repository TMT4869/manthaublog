package com.manthau.authservice.adapter.out.security;

import com.manthau.authservice.adapter.out.persistence.entity.RefreshTokenEntity;
import com.manthau.authservice.adapter.out.persistence.jpa.RefreshTokenJpaRepository;
import com.manthau.authservice.application.dto.IssuedRefreshToken;
import com.manthau.authservice.application.port.out.RefreshTokenPort;
import com.manthau.authservice.domain.model.RefreshToken;
import com.manthau.authservice.domain.model.RefreshTokenRevokeReason;
import com.manthau.authservice.infrastructure.config.AppProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * Stores refresh tokens (as SHA-256 hashes) in PostgreSQL, which is the single source of truth
 * for session state. Redis is intentionally not used here.
 */
@Component
@RequiredArgsConstructor
public class RefreshTokenAdapter implements RefreshTokenPort {
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final RefreshTokenJpaRepository jpaRepository;
    private final AppProperties appProperties;

    @Override
    @Transactional
    public IssuedRefreshToken issue(UUID userId) {
        return issue(userId, UUID.randomUUID());
    }

    @Override
    @Transactional
    public IssuedRefreshToken issue(UUID userId, UUID sessionId) {
        String rawToken = generateSecureToken();
        long ttlMs = appProperties.getJwt().getRefreshTokenExpiration();

        jpaRepository.save(RefreshTokenEntity.builder()
                .userId(userId)
                .familyId(sessionId)
                .tokenHash(hash(rawToken))
                .expiresAt(now().plusNanos(ttlMs * 1_000_000L))
                .build());

        return new IssuedRefreshToken(rawToken, sessionId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<RefreshToken> lockSessionByRawToken(String rawToken) {
        String tokenHash = hash(rawToken);
        // Read only the family id before the lock: an entity loaded now would stay in the
        // persistence context and hide what the previous lock holder committed.
        return jpaRepository.findFamilyIdByTokenHash(tokenHash).flatMap(familyId -> {
            jpaRepository.lockFamily(familyId.toString());
            return jpaRepository.findByTokenHash(tokenHash).map(RefreshTokenAdapter::toDomain);
        });
    }

    @Override
    @Transactional
    public boolean consume(UUID tokenId) {
        return jpaRepository.revokeIfActive(tokenId, now(), RefreshTokenRevokeReason.ROTATED) == 1;
    }

    @Override
    @Transactional
    public void revokeSession(UUID userId, UUID sessionId, RefreshTokenRevokeReason reason) {
        jpaRepository.lockFamily(sessionId.toString());
        jpaRepository.revokeFamily(userId, sessionId, now(), reason);
    }

    private static RefreshToken toDomain(RefreshTokenEntity e) {
        return RefreshToken.builder()
                .id(e.getId())
                .userId(e.getUserId())
                .familyId(e.getFamilyId())
                .expiresAt(e.getExpiresAt())
                .revoked(e.isRevoked())
                .revokedAt(e.getRevokedAt())
                .revokeReason(e.getRevokeReason())
                .createdAt(e.getCreatedAt())
                .build();
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private String generateSecureToken() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String hash(String token) {
        try {
            byte[] hashBytes = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hashBytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
