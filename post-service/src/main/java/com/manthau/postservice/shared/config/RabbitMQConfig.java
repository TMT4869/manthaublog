package com.manthau.postservice.shared.config;

import org.springframework.amqp.core.Binding;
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

/**
 * RabbitMQ topology owned by / consumed by post-service. See docs/14-event-contract.md.
 * Rule: the producer owns its exchange; exchange name == routing key == event type for post events.
 */
@Configuration
public class RabbitMQConfig {

    // Exchanges owned by post-service (topic, durable)
    public static final String POST_SUBMITTED    = "post.submitted";
    public static final String POST_APPROVED     = "post.approved";
    public static final String POST_REJECTED     = "post.rejected";
    public static final String POST_ARCHIVED     = "post.archived";
    public static final String POST_VIEW_TRACKED = "post.view.tracked";

    // Owned by analytics-service; declared here too so the binding works whichever service starts first
    public static final String ANALYTICS_EXCHANGE        = "analytics.events";
    public static final String VIEW_COUNT_UPDATED_KEY    = "view.count.updated";
    public static final String VIEW_COUNT_UPDATED_QUEUE  = "post-service.view.count.updated";

    @Bean
    TopicExchange postSubmittedExchange()    { return new TopicExchange(POST_SUBMITTED); }
    @Bean
    TopicExchange postApprovedExchange()     { return new TopicExchange(POST_APPROVED); }
    @Bean
    TopicExchange postRejectedExchange()     { return new TopicExchange(POST_REJECTED); }
    @Bean
    TopicExchange postArchivedExchange()     { return new TopicExchange(POST_ARCHIVED); }
    @Bean
    TopicExchange postViewTrackedExchange()  { return new TopicExchange(POST_VIEW_TRACKED); }
    @Bean
    TopicExchange analyticsExchange()        { return new TopicExchange(ANALYTICS_EXCHANGE); }

    @Bean
    Queue viewCountUpdatedQueue() {
        return QueueBuilder.durable(VIEW_COUNT_UPDATED_QUEUE).build();
    }

    @Bean
    Binding viewCountUpdatedBinding(Queue viewCountUpdatedQueue, TopicExchange analyticsExchange) {
        return BindingBuilder.bind(viewCountUpdatedQueue).to(analyticsExchange).with(VIEW_COUNT_UPDATED_KEY);
    }

    /**
     * Queues that must exist before this service may publish, even while their consumers are down.
     * Without them the broker confirms an event after routing it to the other queues only, and the
     * missing consumer never sees it. Declared on every new connection, so a rebuilt broker is
     * covered too. Source of truth: ops/rabbitmq/definitions.json (checked by TopologyContractTest).
     */
    @Bean
    Declarables requiredSubscribers(TopicExchange postSubmittedExchange, TopicExchange postApprovedExchange,
                                    TopicExchange postRejectedExchange, TopicExchange postArchivedExchange,
                                    TopicExchange postViewTrackedExchange) {
        Queue viewTracked = QueueBuilder.durable("analytics.post-view-tracked").build();
        return new Declarables(Stream.of(
                deadLetter(),
                subscriber("notification.post.submitted", postSubmittedExchange, "#"),
                subscriber("user.post.approved.queue", postApprovedExchange, "#"),
                subscriber("search.post.approved.queue", postApprovedExchange, "#"),
                subscriber("notification.post.approved", postApprovedExchange, "#"),
                subscriber("search.post.rejected.queue", postRejectedExchange, "#"),
                subscriber("notification.post.rejected", postRejectedExchange, "#"),
                subscriber("user.post.archived.queue", postArchivedExchange, "#"),
                subscriber("search.post.archived.queue", postArchivedExchange, "#"),
                List.of(viewTracked, BindingBuilder.bind(viewTracked).to(postViewTrackedExchange).with("#"))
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
    RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(messageConverter());
        // Unroutable messages come back (CorrelationData.getReturned) instead of being dropped silently.
        template.setMandatory(true);
        return template;
    }
}
