package com.manthau.commentservice;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

/** Migrations run from scratch, entities match the schema (ddl-auto=validate), all beans start. */
@SpringBootTest(properties = {
        "app.outbox.poll-interval-ms=3600000" // tests publish explicitly
})
@Import(Containers.class)
@EnabledIfDockerAvailable
class CommentServiceApplicationTests {

    @Test
    void contextLoads() {
    }
}
