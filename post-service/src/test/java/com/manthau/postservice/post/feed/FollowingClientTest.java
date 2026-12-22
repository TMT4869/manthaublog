package com.manthau.postservice.post.feed;

import com.manthau.postservice.shared.exception.ServiceUnavailableException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FollowingClientTest {

    private static final String A = "11111111-1111-1111-1111-111111111111";
    private static final String B = "22222222-2222-2222-2222-222222222222";

    private HttpServer server;
    private volatile int status = 200;
    private volatile Function<String, String> body;
    private FollowingClient client;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] out = body.apply(String.valueOf(exchange.getRequestURI())).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        client = new FollowingClient("http://127.0.0.1:" + server.getAddress().getPort(),
                Duration.ofSeconds(1), Duration.ofMillis(500), "test-token");
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readsEveryPage() {
        body = uri -> uri.contains("after=" + A)
                ? "{\"userIds\":[\"" + B + "\"],\"nextCursor\":null}"
                : "{\"userIds\":[\"" + A + "\"],\"nextCursor\":\"" + A + "\"}";
        assertThat(client.followedBy(UUID.randomUUID())).isEqualTo(List.of(UUID.fromString(A), UUID.fromString(B)));
    }

    @Test
    void followingNobodyIsAnEmptyListNotAnError() {
        body = _ -> "{\"userIds\":[],\"nextCursor\":null}";
        assertThat(client.followedBy(UUID.randomUUID())).isEmpty();
    }

    @Test
    void anyFailureIsReportedNeverAnEmptyList() {
        body = _ -> "{}";
        assertThatThrownBy(() -> client.followedBy(UUID.randomUUID())).isInstanceOf(ServiceUnavailableException.class);
        status = 500;
        assertThatThrownBy(() -> client.followedBy(UUID.randomUUID())).isInstanceOf(ServiceUnavailableException.class);
        status = 200;
        body = _ -> {
            try { Thread.sleep(1500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return "{}";
        };
        assertThatThrownBy(() -> client.followedBy(UUID.randomUUID())).isInstanceOf(ServiceUnavailableException.class);
        server.stop(0);
        assertThatThrownBy(() -> client.followedBy(UUID.randomUUID())).isInstanceOf(ServiceUnavailableException.class);
    }
}
