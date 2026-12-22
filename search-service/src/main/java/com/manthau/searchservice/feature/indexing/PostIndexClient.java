package com.manthau.searchservice.feature.indexing;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import org.springframework.web.client.HttpClientErrorException;

import java.util.Optional;
import java.util.UUID;

@Component
public class PostIndexClient {

    private final RestClient restClient;

    public PostIndexClient(@Value("${app.post-service.url}") String postServiceUrl,
                           @Value("${app.internal-api.token:}") String internalToken) {
        this.restClient = RestClient.builder()
                .baseUrl(postServiceUrl)
                .defaultHeaders(h -> { if (!internalToken.isBlank()) h.set("X-Internal-Token", internalToken.trim()); })
                .build();
    }

    /**
     * @return the post if it is currently published, empty if post-service answers 404
     *         (missing or not published). Any other failure throws so the event is retried.
     */
    public Optional<InternalPostDto> fetchPublishedPost(UUID postId) {
        try {
            return Optional.ofNullable(restClient.get()
                    .uri("/api/internal/posts/{id}", postId)
                    .retrieve()
                    .body(InternalPostDto.class));
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        }
    }
}
