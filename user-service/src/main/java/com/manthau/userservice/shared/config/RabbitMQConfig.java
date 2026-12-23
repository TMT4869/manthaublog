package com.manthau.userservice.shared.config;

import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitMQConfig {

    public static final String DLX_NAME = "dlx.exchange";
    public static final String DLQ_NAME = "dlq.messages";

    // User exchange & queues
    public static final String USER_EXCHANGE        = "user.exchange";
    public static final String USER_REGISTERED_QUEUE = "user.registered.queue";
    public static final String USER_ROLE_CHANGED_QUEUE = "user.role.changed.queue";

    // Post exchanges (consumed by this service)
    public static final String POST_APPROVED_EXCHANGE = "post.approved";
    public static final String POST_ARCHIVED_EXCHANGE = "post.archived";
    public static final String POST_APPROVED_QUEUE    = "user.post.approved.queue";
    public static final String POST_ARCHIVED_QUEUE    = "user.post.archived.queue";

    public static final String DLX = "dlx.exchange";
    public static final String KEY = "x-dead-letter-exchange";

    // --- Exchanges ---

    @Bean
    TopicExchange userExchange() {
        return new TopicExchange(USER_EXCHANGE);
    }

    @Bean
    TopicExchange postApprovedExchange() {
        return new TopicExchange(POST_APPROVED_EXCHANGE);
    }

    @Bean
    TopicExchange postArchivedExchange() {
        return new TopicExchange(POST_ARCHIVED_EXCHANGE);
    }

    // --- Queues ---

    @Bean
    Queue userRegisteredQueue() {
        return QueueBuilder.durable(USER_REGISTERED_QUEUE)
                .withArgument(KEY, DLX)
                .build();
    }

    @Bean
    Queue userRoleChangedQueue() {
        return QueueBuilder.durable(USER_ROLE_CHANGED_QUEUE)
                .withArgument(KEY, DLX)
                .build();
    }

    @Bean
    Queue postApprovedQueue() {
        return QueueBuilder.durable(POST_APPROVED_QUEUE)
                .withArgument(KEY, DLX)
                .build();
    }

    @Bean
    Queue postArchivedQueue() {
        return QueueBuilder.durable(POST_ARCHIVED_QUEUE)
                .withArgument(KEY, DLX)
                .build();
    }

    // --- Bindings ---

    @Bean
    Binding userRegisteredBinding(Queue userRegisteredQueue, TopicExchange userExchange) {
        return BindingBuilder.bind(userRegisteredQueue).to(userExchange).with("user.registered");
    }

    @Bean
    Binding userRoleChangedBinding(Queue userRoleChangedQueue, TopicExchange userExchange) {
        return BindingBuilder.bind(userRoleChangedQueue).to(userExchange).with("user.role.changed");
    }

    @Bean
    Binding postApprovedBinding(Queue postApprovedQueue, TopicExchange postApprovedExchange) {
        return BindingBuilder.bind(postApprovedQueue).to(postApprovedExchange).with("#");
    }

    @Bean
    Binding postArchivedBinding(Queue postArchivedQueue, TopicExchange postArchivedExchange) {
        return BindingBuilder.bind(postArchivedQueue).to(postArchivedExchange).with("#");
    }

    // Dead-letter target for messages rejected after listener retries are exhausted.
    // Declared identically by every Java consumer so it exists whichever starts first.
    @Bean
    FanoutExchange deadLetterExchange() {
        return new FanoutExchange(DLX_NAME);
    }

    @Bean
    Queue deadLetterQueue() {
        return QueueBuilder.durable(DLQ_NAME).build();
    }

    @Bean
    Binding deadLetterBinding(Queue deadLetterQueue, FanoutExchange deadLetterExchange) {
        return BindingBuilder.bind(deadLetterQueue).to(deadLetterExchange);
    }

    /**
     * Queues that must exist before this service may publish, even while their consumers are down.
     * Declared on every new connection, so a rebuilt broker is covered too.
     * Source of truth: ops/rabbitmq/definitions.json (checked by TopologyContractTest).
     */
    @Bean
    Declarables requiredSubscribers(TopicExchange userExchange) {
        Queue search = QueueBuilder.durable("search.user.profile.updated.queue").withArgument(KEY, DLX).build();
        return new Declarables(search, BindingBuilder.bind(search).to(userExchange).with("user.profile.updated"));
    }

    // --- Infrastructure ---

    @Bean
    MessageConverter messageConverter() {
        return new JacksonJsonMessageConverter();
    }

    @Bean
    RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory, MessageConverter messageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(messageConverter);
        template.setMandatory(true); // unroutable messages come back instead of vanishing
        return template;
    }
}
