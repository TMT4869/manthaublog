package com.manthau.commentservice.comment.create;

import com.manthau.commentservice.shared.exception.NotFoundException;
import com.manthau.commentservice.shared.exception.ServiceUnavailableException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.UUID;

/** Asks post-service (internal API) whether a post is open for comments. */
@Component
public class PostClient {

    private final RestClient restClient;

    public PostClient(@Value("${app.post-service.url}") String baseUrl,
                      @Value("${app.post-service.connect-timeout:1s}") Duration connectTimeout,
                      @Value("${app.post-service.read-timeout:3s}") Duration readTimeout,
                           @Value("${app.internal-api.token:}") String internalToken) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        this.restClient = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(h -> { if (!internalToken.isBlank()) h.set("X-Internal-Token", internalToken.trim()); }).build();
    }

    /**
     * @throws NotFoundException           the post does not exist or is not published
     * @throws ServiceUnavailableException post-service could not tell; the client may retry
     */
    public void requirePublished(UUID postId) {
        try {
            restClient.get().uri("/api/internal/posts/{id}", postId).retrieve().toBodilessEntity();
        } catch (HttpClientErrorException.NotFound e) {
            throw new NotFoundException("Post not found");
        } catch (RestClientException e) {
            throw new ServiceUnavailableException("Cannot check the post right now, please retry", e);
        }
    }
}
