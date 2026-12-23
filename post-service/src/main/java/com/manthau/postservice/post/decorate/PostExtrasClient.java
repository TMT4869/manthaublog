package com.manthau.postservice.post.decorate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Batch lookup of the authors a post page shows, owned by user-service. They are extras:
 * if user-service is down the post is still returned, without them.
 */
@Component
public class PostExtrasClient {

    private static final Logger log = LoggerFactory.getLogger(PostExtrasClient.class);

    private final RestClient users;

    public PostExtrasClient(@Value("${app.user-service.url}") String userServiceUrl,
                            @Value("${app.internal-api.token:}") String internalToken) {
        this.users = client(userServiceUrl, internalToken);
    }

    private static RestClient client(String baseUrl, String token) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(500));
        factory.setReadTimeout(Duration.ofSeconds(1));
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(h -> { if (!token.isBlank()) h.set("X-Internal-Token", token.trim()); }).build();
    }

    /** Authors by id; empty when user-service cannot be reached. */
    public Map<UUID, PostAuthorDto> authors(Collection<UUID> ids) {
        try {
            List<PostAuthorDto> found = users.get()
                    .uri("/api/internal/users/profiles?ids={ids}", join(ids))
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return found == null ? Map.of() : found.stream()
                    .collect(Collectors.toMap(PostAuthorDto::id, Function.identity()));
        } catch (RestClientException e) {
            log.warn("Cannot load post authors: {}", e.getMessage());
            return Map.of();
        }
    }

    private static String join(Collection<UUID> ids) {
        return ids.stream().map(UUID::toString).collect(Collectors.joining(","));
    }
}
