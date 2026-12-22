package com.manthau.postservice.post.feed;

import com.manthau.postservice.shared.exception.ServiceUnavailableException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Reads the follow graph from its owner, user-service (internal API, not routed by the gateway). */
@Component
public class FollowingClient {

    private static final int PAGE_SIZE = 1000;

    private final RestClient restClient;

    public FollowingClient(@Value("${app.user-service.url}") String baseUrl,
                           @Value("${app.user-service.connect-timeout:1s}") Duration connectTimeout,
                           @Value("${app.user-service.read-timeout:3s}") Duration readTimeout,
                           @Value("${app.internal-api.token:}") String internalToken) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(h -> { if (!internalToken.isBlank()) h.set("X-Internal-Token", internalToken.trim()); }).build();
    }

    record FollowingPage(List<UUID> userIds, UUID nextCursor) {}

    /**
     * Every author the user follows. Empty means "follows nobody"; any lookup problem throws,
     * so callers never mistake a failure for an empty feed.
     */
    public List<UUID> followedBy(UUID userId) {
        List<UUID> all = new ArrayList<>();
        UUID after = null;
        try {
            do {
                UUID cursor = after;
                FollowingPage page = restClient.get()
                        .uri(b -> {
                            b.path("/api/internal/users/{id}/following").queryParam("size", PAGE_SIZE);
                            if (cursor != null) b.queryParam("after", cursor);
                            return b.build(userId);
                        })
                        .retrieve()
                        .body(FollowingPage.class);
                if (page == null || page.userIds() == null) {
                    throw new ServiceUnavailableException("Cannot load followed authors", null);
                }
                all.addAll(page.userIds());
                after = page.nextCursor();
            } while (after != null);
        } catch (RestClientException e) {
            throw new ServiceUnavailableException("Cannot load followed authors", e);
        }
        return all;
    }
}
