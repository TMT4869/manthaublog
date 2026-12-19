package com.manthau.commentservice.shared.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

    /** Locks a batch of pending events; SKIP LOCKED lets several instances of this service publish in parallel. */
    @Query(value = """
            SELECT * FROM outbox_events
            WHERE published_at IS NULL
            ORDER BY created_at
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEvent> lockPendingBatch(@Param("limit") int limit);

    /** Creation time of the oldest event still waiting to be published. */
    @Query("SELECT min(e.createdAt) FROM OutboxEvent e WHERE e.publishedAt IS NULL")
    Optional<Instant> oldestPending();
}
