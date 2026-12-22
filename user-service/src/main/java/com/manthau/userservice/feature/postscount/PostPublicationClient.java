package com.manthau.userservice.feature.postscount;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/** Reads publication states from their owner, post-service. Failures propagate to the caller. */
@Component
public class PostPublicationClient {

    private static final int PAGE_SIZE = 500;

    private final RestClient restClient;

    public PostPublicationClient(@Value("${app.post-service.url}") String baseUrl,
                                 @Value("${app.post-service.connect-timeout:1s}") Duration connectTimeout,
                                 @Value("${app.post-service.read-timeout:5s}") Duration readTimeout,
                           @Value("${app.internal-api.token:}") String internalToken) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(h -> { if (!internalToken.isBlank()) h.set("X-Internal-Token", internalToken.trim()); }).build();
    }

    public record Page(List<PostPublication> items, UUID nextCursor) {}

    public PostPublication get(UUID postId) {
        return required(restClient.get().uri("/api/internal/posts/{id}/publication-state", postId)
                .retrieve().body(PostPublication.class));
    }

    public Page page(UUID after) {
        return required(restClient.get()
                .uri(b -> {
                    b.path("/api/internal/posts/publication-states").queryParam("size", PAGE_SIZE);
                    if (after != null) b.queryParam("after", after);
                    return b.build();
                })
                .retrieve().body(Page.class));
    }

    private static <T> T required(T body) {
        if (body == null) throw new IllegalStateException("Empty response from post-service");
        return body;
    }
}
