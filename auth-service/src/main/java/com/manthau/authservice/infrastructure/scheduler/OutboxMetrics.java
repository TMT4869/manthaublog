package com.manthau.authservice.infrastructure.scheduler;

import com.manthau.authservice.adapter.out.persistence.jpa.OutboxEventJpaRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** outbox.oldest.pending.age: seconds the oldest unpublished event has been waiting, 0 if none. */
@Component
@RequiredArgsConstructor
public class OutboxMetrics implements MeterBinder {

    private final OutboxEventJpaRepository repository;

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("outbox.oldest.pending.age", this, OutboxMetrics::oldestPendingSeconds)
                .description("Age of the oldest unpublished outbox event")
                .baseUnit("seconds")
                .register(registry);
    }

    double oldestPendingSeconds() {
        return repository.oldestPending()
                .map(t -> Duration.between(t, LocalDateTime.now(ZoneOffset.UTC)).toMillis() / 1000.0)
                .orElse(0.0);
    }
}
