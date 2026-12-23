package com.manthau.userservice;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

/** Migrations run from scratch, entities match the schema (ddl-auto=validate), all beans start. */
@SpringBootTest
@Import(Containers.class)
@EnabledIfDockerAvailable
class UserServiceApplicationTests {

    @Test
    void contextLoads() {
    }
}
