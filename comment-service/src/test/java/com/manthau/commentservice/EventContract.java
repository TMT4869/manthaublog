package com.manthau.commentservice;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Samples shared by Java and Go tests: contracts/events/&lt;event&gt;.json. */
public final class EventContract {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private EventContract() {}

    public static String sample(String event) {
        Path file = Path.of("..", "contracts", "events", event + ".json");
        assumeTrue(Files.exists(file), "repository root not available");
        try {
            return Files.readString(file);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** Same field names and JSON types as the sample. */
    public static void assertMatches(String event, String payload) {
        assertThat(shape(MAPPER.readTree(payload))).isEqualTo(shape(MAPPER.readTree(sample(event))));
    }

    private static Map<String, String> shape(JsonNode node) {
        Map<String, String> shape = new TreeMap<>();
        node.properties().forEach(e -> shape.put(e.getKey(), e.getValue().getNodeType().name()));
        return shape;
    }
}
