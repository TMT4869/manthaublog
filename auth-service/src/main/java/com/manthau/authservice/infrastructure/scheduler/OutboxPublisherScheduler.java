package com.manthau.authservice.infrastructure.scheduler;

import com.manthau.authservice.adapter.out.persistence.entity.OutboxEventEntity;
import com.manthau.authservice.adapter.out.persistence.jpa.OutboxEventJpaRepository;
import com.manthau.authservice.infrastructure.config.RabbitMQConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.AmqpIOException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sends committed outbox rows to RabbitMQ. A row is marked published only after the broker
 * confirmed it and did not return it as unroutable. If the process dies between the confirm and
 * the commit, the row is sent again with the same eventId (the row id).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxPublisherScheduler {

    private final OutboxEventJpaRepository outboxRepository;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;

    @Value("${app.outbox.batch-size:100}")
    private int batchSize;

    @Value("${app.outbox.confirm-timeout-ms:5000}")
    private long confirmTimeoutMs;

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:1000}")
    @Transactional
    public void publishPending() {
        List<OutboxEventEntity> batch = outboxRepository.lockPendingBatch(batchSize);
        // Once an event of an aggregate fails, its later events wait for the next tick.
        Set<UUID> blocked = new HashSet<>();
        for (OutboxEventEntity event : batch) {
            if (blocked.contains(event.getAggregateId())) continue;
            try {
                send(event);
                event.setPublishedAt(LocalDateTime.now(ZoneOffset.UTC));
                event.setLastError(null);
                log.info("Published {} eventId={} aggregateId={}",
                        event.getEventType(), event.getId(), event.getAggregateId());
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                blocked.add(event.getAggregateId());
                event.setAttempts(event.getAttempts() + 1);
                event.setLastError(String.valueOf(e.getMessage()));
                log.warn("Outbox event {} ({}) not published, attempt {}: {}",
                        event.getId(), event.getEventType(), event.getAttempts(), e.getMessage());
                outboxRepository.save(event);
                // Broker down or silent: the rest of the batch would only wait for the same timeout.
                if (isBrokerUnavailable(e)) return;
                continue;
            }
            outboxRepository.save(event);
        }
    }

    private static boolean isBrokerUnavailable(Exception e) {
        return e instanceof AmqpConnectException || e instanceof AmqpIOException
                || e instanceof TimeoutException || e instanceof InterruptedException;
    }

    private void send(OutboxEventEntity event) throws Exception {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setContentEncoding(StandardCharsets.UTF_8.name());
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        props.setMessageId(event.getId().toString());
        props.setType(event.getEventType());

        CorrelationData correlation = new CorrelationData(event.getId().toString());
        rabbitTemplate.send(RabbitMQConfig.USER_EXCHANGE, event.getEventType(),
                new Message(body(event), props), correlation);

        CorrelationData.Confirm confirm = correlation.getFuture().get(confirmTimeoutMs, TimeUnit.MILLISECONDS);
        if (!confirm.ack()) {
            throw new IllegalStateException("broker nack: " + confirm.reason());
        }
        if (correlation.getReturned() != null) {
            throw new IllegalStateException("unroutable, no queue bound to " + event.getEventType()
                    + ": " + correlation.getReturned().getReplyText());
        }
    }

    /** Envelope fields are added here, so rows written by an older version get them as well. */
    private byte[] body(OutboxEventEntity event) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", event.getId().toString());
        payload.put("eventType", event.getEventType());
        payload.put("occurredAt", event.getCreatedAt().toInstant(ZoneOffset.UTC).toString());
        if (event.getTraceId() != null) payload.put("traceId", event.getTraceId());
        payload.putAll(objectMapper.readValue(event.getPayload(), new TypeReference<Map<String, Object>>() {}));
        return objectMapper.writeValueAsBytes(payload);
    }
}
