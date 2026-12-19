package com.manthau.commentservice.shared.outbox;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.manthau.commentservice.shared.web.TraceFilter;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Appends an event to the outbox inside the caller's transaction. Nothing reaches RabbitMQ
 * unless that transaction commits; {@link OutboxPublisher} sends it afterwards.
 */
@Component
@RequiredArgsConstructor
public class OutboxWriter {

    private final OutboxEventRepository repository;
    private final ObjectMapper objectMapper;

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID append(String aggregateType, UUID aggregateId, String eventType, Map<String, ?> fields) {
        UUID eventId = UUID.randomUUID();
        Instant now = Instant.now();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", eventId.toString());
        payload.put("eventType", eventType);
        payload.put("occurredAt", now.toString());
        String traceId = MDC.get(TraceFilter.TRACE_ID);
        if (traceId != null) payload.put("traceId", traceId);
        payload.putAll(fields);

        try {
            repository.save(OutboxEvent.builder()
                    .id(eventId)
                    .aggregateType(aggregateType)
                    .aggregateId(aggregateId)
                    .eventType(eventType)
                    .payload(objectMapper.writeValueAsString(payload))
                    .createdAt(now)
                    .build());
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot serialize outbox payload for " + eventType, e);
        }
        return eventId;
    }
}
