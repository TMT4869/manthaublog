package com.manthau.postservice.shared.outbox;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Item 6: a row is marked published only on broker ack and when it was routed to a queue. */
@ExtendWith(MockitoExtension.class)
class OutboxPublisherTest {

    @Mock OutboxEventRepository repository;
    @Mock RabbitTemplate rabbitTemplate;
    OutboxPublisher publisher;

    @BeforeEach
    void setUp() {
        publisher = new OutboxPublisher(repository, rabbitTemplate);
        ReflectionTestUtils.setField(publisher, "batchSize", 100);
        ReflectionTestUtils.setField(publisher, "confirmTimeoutMs", 1000L);
    }

    private static OutboxEvent event(UUID aggregateId) {
        return OutboxEvent.builder().id(UUID.randomUUID()).aggregateType("post").aggregateId(aggregateId)
                .eventType("post.approved").payload("{\"postId\":\"x\"}").createdAt(Instant.now()).build();
    }

    private void brokerAnswers(boolean ack, boolean returned) {
        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(3);
            if (returned) {
                cd.setReturned(new ReturnedMessage(new Message(new byte[0], new MessageProperties()),
                        312, "NO_ROUTE", "post.approved", "post.approved"));
            }
            cd.getFuture().complete(new CorrelationData.Confirm(ack, ack ? null : "nack"));
            return null;
        }).when(rabbitTemplate).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    }

    @Test
    void ackedAndRoutedIsMarkedPublishedWithStableMessageId() {
        OutboxEvent e = event(UUID.randomUUID());
        when(repository.lockPendingBatch(100)).thenReturn(List.of(e));
        brokerAnswers(true, false);

        publisher.publishPending();

        assertThat(e.getPublishedAt()).isNotNull();
        verify(rabbitTemplate).send(eq("post.approved"), eq("post.approved"),
                argThat((Message m) -> e.getId().toString().equals(m.getMessageProperties().getMessageId())),
                any(CorrelationData.class));
    }

    @Test
    void nackLeavesRowPendingAndCountsAttempt() {
        OutboxEvent e = event(UUID.randomUUID());
        when(repository.lockPendingBatch(100)).thenReturn(List.of(e));
        brokerAnswers(false, false);

        publisher.publishPending();

        assertThat(e.getPublishedAt()).isNull();
        assertThat(e.getAttempts()).isEqualTo(1);
        assertThat(e.getLastError()).contains("nack");
    }

    @Test
    void unroutableIsNotMarkedPublished() {
        OutboxEvent e = event(UUID.randomUUID());
        when(repository.lockPendingBatch(100)).thenReturn(List.of(e));
        brokerAnswers(true, true);

        publisher.publishPending();

        assertThat(e.getPublishedAt()).isNull();
        assertThat(e.getLastError()).contains("unroutable");
    }

    @Test
    void laterEventsOfSameAggregateWaitAfterFailure() {
        UUID post = UUID.randomUUID();
        OutboxEvent first = event(post);
        OutboxEvent second = event(post);
        OutboxEvent other = event(UUID.randomUUID());
        when(repository.lockPendingBatch(100)).thenReturn(List.of(first, second, other));
        doAnswer(inv -> {
            Message m = inv.getArgument(2);
            CorrelationData cd = inv.getArgument(3);
            boolean ack = !m.getMessageProperties().getMessageId().equals(first.getId().toString());
            cd.getFuture().complete(new CorrelationData.Confirm(ack, ack ? null : "nack"));
            return null;
        }).when(rabbitTemplate).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        publisher.publishPending();

        assertThat(first.getPublishedAt()).isNull();
        assertThat(second.getPublishedAt()).isNull();   // not sent out of order
        assertThat(other.getPublishedAt()).isNotNull(); // other posts are unaffected
        verify(rabbitTemplate, times(2)).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    }
}
