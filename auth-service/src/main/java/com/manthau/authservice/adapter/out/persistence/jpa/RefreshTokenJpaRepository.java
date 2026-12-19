package com.manthau.authservice.adapter.out.persistence.jpa;

import com.manthau.authservice.adapter.out.persistence.entity.RefreshTokenEntity;
import com.manthau.authservice.domain.model.RefreshTokenRevokeReason;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

public interface RefreshTokenJpaRepository extends JpaRepository<RefreshTokenEntity, UUID> {
    Optional<RefreshTokenEntity> findByTokenHash(String tokenHash);

    @Query("SELECT r.familyId FROM RefreshTokenEntity r WHERE r.tokenHash = :tokenHash")
    Optional<UUID> findFamilyIdByTokenHash(@Param("tokenHash") String tokenHash);

    /**
     * Exclusive lock on one session, released at commit/rollback and re-entrant in a transaction.
     * Advisory, so it also covers the token a concurrent refresh has not inserted yet, which a
     * lock on the existing token rows could not.
     */
    @Query(value = "SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(:familyId, 7))", nativeQuery = true)
    Integer lockFamily(@Param("familyId") String familyId);

    /**
     * Conditional update: the row lock taken by the first UPDATE makes a concurrent one wait,
     * then re-check {@code revoked = false} and match nothing. Returns the number of rows changed.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE RefreshTokenEntity r
               SET r.revoked = true, r.revokedAt = :now, r.revokeReason = :reason
             WHERE r.id = :id AND r.revoked = false AND r.expiresAt > :now
            """)
    int revokeIfActive(@Param("id") UUID id,
                       @Param("now") LocalDateTime now,
                       @Param("reason") RefreshTokenRevokeReason reason);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE RefreshTokenEntity r
               SET r.revoked = true, r.revokedAt = :now, r.revokeReason = :reason
             WHERE r.familyId = :familyId AND r.userId = :userId AND r.revoked = false
            """)
    int revokeFamily(@Param("userId") UUID userId,
                     @Param("familyId") UUID familyId,
                     @Param("now") LocalDateTime now,
                     @Param("reason") RefreshTokenRevokeReason reason);
}
