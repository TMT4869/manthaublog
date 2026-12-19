package com.manthau.searchservice.shared.config;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.config.ContainerCustomizer;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Every listener logs with the traceId and eventId of the message it is handling. */
@Configuration
@Slf4j
public class EventLogContextConfig {

    @Bean
    ContainerCustomizer<SimpleMessageListenerContainer> eventLogContext(ObjectMapper objectMapper) {
        return container -> container.setAfterReceivePostProcessors(message -> {
            // Listener threads are reused: overwrite (or clear) what the previous message left.
            set("eventId", message.getMessageProperties().getMessageId());
            set("traceId", traceId(objectMapper, message));
            log.info("Received {} from {}", message.getMessageProperties().getReceivedRoutingKey(),
                    message.getMessageProperties().getConsumerQueue());
            return message;
        });
    }

    private static String traceId(ObjectMapper objectMapper, Message message) {
        try {
            JsonNode traceId = objectMapper.readTree(message.getBody()).get("traceId");
            return traceId != null && traceId.isString() ? traceId.stringValue() : null;
        } catch (RuntimeException e) {
            return null; // not JSON: the listener reports it
        }
    }

    private static void set(String key, String value) {
        if (value != null) MDC.put(key, value);
        else MDC.remove(key);
    }
}
