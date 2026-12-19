package com.manthau.authservice.infrastructure.config;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Exchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

/**
 * ops/rabbitmq/definitions.json is the one source of the broker topology. Whatever this service
 * declares must be in it with the same arguments, or one of the two would be refused by the broker.
 */
class TopologyContractTest {

    private static final Path DEFINITIONS = Path.of("..", "ops", "rabbitmq", "definitions.json");

    @Test
    void everythingDeclaredHereIsInTheDefinitions() throws Exception {
        assumeTrue(Files.exists(DEFINITIONS), "repository root not available");
        ObjectMapper mapper = new ObjectMapper();
        JsonNode defs = mapper.readTree(Files.readString(DEFINITIONS));
        Set<String> known = new HashSet<>();
        defs.get("exchanges").forEach(e -> known.add(
                "exchange " + e.get("name").stringValue() + " " + e.get("type").stringValue()));
        defs.get("queues").forEach(q -> known.add(
                "queue " + q.get("name").stringValue() + " " + mapper.convertValue(q.get("arguments"), Map.class)));
        defs.get("bindings").forEach(b -> known.add("binding " + b.get("source").stringValue() + " -> "
                + b.get("destination").stringValue() + " " + b.get("routing_key").stringValue()));

        List<String> declared = new ArrayList<>();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ConnectionFactory.class, () -> mock(ConnectionFactory.class));
            context.register(RabbitMQConfig.class);
            context.refresh();
            context.getBeansOfType(Declarable.class).values().forEach(d -> declared.add(describe(d)));
            context.getBeansOfType(Declarables.class).values().forEach(
                    all -> all.getDeclarables().forEach(d -> declared.add(describe(d))));
        }

        assertThat(declared).isNotEmpty();
        assertThat(known).containsAll(declared);
    }

    private static String describe(Declarable d) {
        return switch (d) {
            case Exchange e -> "exchange " + e.getName() + " " + e.getType();
            case Queue q -> "queue " + q.getName() + " " + q.getArguments();
            case Binding b -> "binding " + b.getExchange() + " -> " + b.getDestination() + " " + b.getRoutingKey();
            default -> throw new IllegalStateException("unexpected " + d);
        };
    }
}
