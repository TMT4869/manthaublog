package com.manthau.userservice.shared.idempotency;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records that a consumer handled an event. Must run inside the transaction that applies the
 * event's side effect: if that transaction rolls back, the record disappears with it.
 */
@Component
@RequiredArgsConstructor
public class ProcessedEvents {

    private final JdbcTemplate jdbc;

    /** @return true if this is the first time {@code consumer} sees {@code eventId}. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean markProcessed(String consumer, String eventId) {
        int inserted = jdbc.update(
                "INSERT INTO processed_events (consumer, event_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                consumer, eventId);
        return inserted == 1;
    }

    /**
     * Messages produced before eventId existed carry none; fall back to a key that is stable for
     * that business event (type + entity), which matches the previous dedupe behaviour.
     */
    public static String eventKey(String eventId, String eventType, Object entityId) {
        return (eventId != null && !eventId.isBlank()) ? eventId : "legacy:" + eventType + ":" + entityId;
    }
}
