package com.manthau.postservice.post.decorate;

import com.manthau.postservice.post.domain.PostStatus;
import com.manthau.postservice.post.list.PostSummaryDto;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PostResponseDecoratorTest {

    private static final UUID AUTHOR = UUID.randomUUID();

    private HttpServer server;
    private volatile int status = 200;
    private volatile String lastQuery;
    private PostResponseDecorator decorator;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastQuery = exchange.getRequestURI().getQuery();
            String json = "[{\"id\":\"" + AUTHOR + "\",\"username\":\"jane\",\"displayName\":\"Jane\",\"avatarUrl\":null}]";
            byte[] out = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        decorator = new PostResponseDecorator(new PostExtrasClient(url, "test-token"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void addsTheAuthorToEveryPost() {
        assertThat(decorated()).hasSize(2).allSatisfy(p -> assertThat(p.author().username()).isEqualTo("jane"));
        assertThat(lastQuery).as("one lookup, each author once").isEqualTo("ids=" + AUTHOR);
    }

    @Test
    void postsAreStillReturnedWhenUserServiceFails() {
        status = 503;

        assertThat(decorated()).hasSize(2).allSatisfy(p -> assertThat(p.author()).isNull());
    }

    @SuppressWarnings("unchecked")
    private List<PostSummaryDto> decorated() {
        Page<PostSummaryDto> page = new PageImpl<>(List.of(post(), post()));
        return ((Page<PostSummaryDto>) decorator.beforeBodyWrite(page, null, null, null, null, null)).getContent();
    }

    private static PostSummaryDto post() {
        return new PostSummaryDto(UUID.randomUUID(), 0, AUTHOR, "Title", "title", null, null, "en", PostStatus.published,
                1, 0, null, List.of(), null, null, null);
    }
}
