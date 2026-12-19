package com.manthau.authservice;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

/** Migrations run from scratch, entities match the schema (ddl-auto=validate), all beans start. */
@SpringBootTest(properties = {
        "spring.security.oauth2.client.registration.google.client-id=test",
        "spring.security.oauth2.client.registration.google.client-secret=test",
        "spring.security.oauth2.client.registration.github.client-id=test",
        "spring.security.oauth2.client.registration.github.client-secret=test",
        "app.outbox.poll-interval-ms=3600000" // tests publish explicitly
})
@Import(Containers.class)
@EnabledIfDockerAvailable
class AuthServiceApplicationTests {

    @Test
    void contextLoads() {
    }
}
