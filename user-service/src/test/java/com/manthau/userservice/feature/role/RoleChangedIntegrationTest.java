package com.manthau.userservice.feature.role;

import com.manthau.userservice.Containers;
import com.manthau.userservice.EventContract;
import com.manthau.userservice.feature.role.RoleChangedConsumer.RoleChangedEvent;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "app.posts-count.initial-delay-ms=3600000"
})
@Import(Containers.class)
@EnabledIfDockerAvailable
class RoleChangedIntegrationTest {

    @Autowired RoleChangedConsumer consumer;
    @Autowired RabbitTemplate rabbit;
    @Autowired JdbcTemplate jdbc;

    private List<String> role(UUID user) {
        return jdbc.queryForList("SELECT role FROM account_roles WHERE user_id = ?", String.class, user);
    }

    @Test
    void lateAndRepeatedChangesDoNotRestoreAnOldRole() {
        UUID user = UUID.randomUUID();
        consumer.handle(new RoleChangedEvent(user, "READER", 8));
        consumer.handle(new RoleChangedEvent(user, "AUTHOR", 7));
        consumer.handle(new RoleChangedEvent(user, "READER", 8));
        assertThat(role(user)).containsExactly("READER");
        consumer.handle(new RoleChangedEvent(user, "EDITOR", 9));
        assertThat(role(user)).containsExactly("EDITOR");
    }

    @Test
    void theMessageOfAuthServiceIsStored() throws Exception {
        UUID user = UUID.fromString("7c9e6679-7425-40de-944b-e07fc1f90ae7"); // in the contract sample
        Message message = MessageBuilder.withBody(EventContract.sample("user.role.changed").getBytes())
                .setContentType("application/json").build();
        rabbit.send("user.exchange", "user.role.changed", message);
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (role(user).isEmpty() && Instant.now().isBefore(deadline)) Thread.sleep(100);
        assertThat(role(user)).containsExactly("AUTHOR");
    }
}
