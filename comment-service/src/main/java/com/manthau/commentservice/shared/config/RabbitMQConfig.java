package com.manthau.commentservice.shared.config;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.stream.Stream;

@Configuration
public class RabbitMQConfig {

    public static final String COMMENT_CREATED = "comment.created";

    @Bean
    TopicExchange commentCreatedExchange() {
        return new TopicExchange(COMMENT_CREATED, true, false);
    }

    /**
     * Queues that must exist before this service may publish, even while their consumers are down.
     * Without them the broker confirms an event after routing it to the other queues only, and the
     * missing consumer never sees it. Declared on every new connection, so a rebuilt broker is
     * covered too. Source of truth: ops/rabbitmq/definitions.json (checked by TopologyContractTest).
     */
    @Bean
    Declarables requiredSubscribers(TopicExchange commentCreatedExchange) {
        return new Declarables(Stream.of(
                deadLetter(),
                subscriber("notification.comment.created", commentCreatedExchange, "#")
        ).flatMap(List::stream).toList());
    }

    private static List<Declarable> subscriber(String queue, TopicExchange exchange, String routingKey) {
        Queue q = QueueBuilder.durable(queue).withArgument("x-dead-letter-exchange", "dlx.exchange").build();
        return List.of(q, BindingBuilder.bind(q).to(exchange).with(routingKey));
    }

    private static List<Declarable> deadLetter() {
        FanoutExchange dlx = new FanoutExchange("dlx.exchange");
        Queue dlq = QueueBuilder.durable("dlq.messages").build();
        return List.of(dlx, dlq, BindingBuilder.bind(dlq).to(dlx));
    }

    @Bean
    JacksonJsonMessageConverter messageConverter() {
        return new JacksonJsonMessageConverter();
    }

    @Bean
    RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory,
                                  JacksonJsonMessageConverter messageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(messageConverter);
        template.setMandatory(true); // unroutable messages come back instead of vanishing
        return template;
    }
}
