package com.manthau.userservice.shared.outbox;

import com.manthau.userservice.shared.config.RabbitMQConfig;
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

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Sends committed outbox rows to RabbitMQ. A row is marked published only after the broker
 * confirmed it (ack) and did not return it as unroutable. If the process dies between the
 * confirm and the commit, the row is sent again with the same eventId; consumers dedupe on it.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxPublisher {

    private final OutboxEventRepository repository;
    private final RabbitTemplate rabbitTemplate;

    @Value("${app.outbox.batch-size:100}")
    private int batchSize;

    @Value("${app.outbox.confirm-timeout-ms:5000}")
    private long confirmTimeoutMs;

    @Scheduled(fixedDelayString = "${app.outbox.poll-interval-ms:1000}")
    @Transactional
    public void publishPending() {
        List<OutboxEvent> batch = repository.lockPendingBatch(batchSize);
        // Keep per-aggregate order: once an event of an aggregate fails, its later events wait for the next tick.
        Set<UUID> blocked = new HashSet<>();
        for (OutboxEvent event : batch) {
            if (blocked.contains(event.getAggregateId())) continue;
            try {
                send(event);
                event.setPublishedAt(Instant.now());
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
                repository.save(event);
                // Broker down or silent: the rest of the batch would only wait for the same timeout.
                if (isBrokerUnavailable(e)) return;
                continue;
            }
            repository.save(event);
        }
    }

    /** Contract: every user event goes to user.exchange, routed by event type. */
    private static String exchangeFor(OutboxEvent event) {
        return RabbitMQConfig.USER_EXCHANGE;
    }

    private static boolean isBrokerUnavailable(Exception e) {
        return e instanceof AmqpConnectException || e instanceof AmqpIOException
                || e instanceof TimeoutException || e instanceof InterruptedException;
    }

    void send(OutboxEvent event) throws Exception {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setContentEncoding(StandardCharsets.UTF_8.name());
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        props.setMessageId(event.getId().toString());
        props.setType(event.getEventType());
        Message message = new Message(event.getPayload().getBytes(StandardCharsets.UTF_8), props);

        CorrelationData correlation = new CorrelationData(event.getId().toString());
        rabbitTemplate.send(exchangeFor(event), event.getEventType(), message, correlation);

        CorrelationData.Confirm confirm = correlation.getFuture().get(confirmTimeoutMs, TimeUnit.MILLISECONDS);
        if (!confirm.ack()) {
            throw new IllegalStateException("broker nack: " + confirm.reason());
        }
        if (correlation.getReturned() != null) {
            throw new IllegalStateException("unroutable, no queue bound to " + event.getEventType()
                    + ": " + correlation.getReturned().getReplyText());
        }
    }
}
