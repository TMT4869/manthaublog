package com.manthau.postservice.post.decorate;

import com.manthau.postservice.library.LibraryItem;
import com.manthau.postservice.library.LibraryPage;
import com.manthau.postservice.post.get.PostDetailDto;
import com.manthau.postservice.post.list.PostSummaryDto;
import lombok.RequiredArgsConstructor;
import org.springframework.core.MethodParameter;
import org.springframework.data.domain.Page;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Adds the author to every post response, after the database transaction has ended,
 * so no connection is held while user-service answers. Post pages hold at most 100 posts,
 * which is also the limit of the batch endpoint.
 */
@RestControllerAdvice
@RequiredArgsConstructor
public class PostResponseDecorator implements ResponseBodyAdvice<Object> {

    private final PostExtrasClient extras;

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        Class<?> type = returnType.getParameterType();
        return Page.class.isAssignableFrom(type) || PostDetailDto.class.isAssignableFrom(type)
                || LibraryPage.class.isAssignableFrom(type) || ResponseEntity.class.isAssignableFrom(type);
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
                                  Class<? extends HttpMessageConverter<?>> converterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (body instanceof PostDetailDto post) {
            Map<UUID, PostAuthorDto> authors = extras.authors(List.of(post.authorId()));
            return post.with(authors.get(post.authorId()));
        }
        if (body instanceof Page<?> page && !page.isEmpty()
                && page.getContent().getFirst() instanceof PostSummaryDto) {
            UnaryOperator<PostSummaryDto> decorate = decorator(page.getContent().stream().map(PostSummaryDto.class::cast).toList());
            return page.map(item -> decorate.apply((PostSummaryDto) item));
        }
        if (body instanceof LibraryPage(List<LibraryItem> items, String nextCursor) && !items.isEmpty()) {
            UnaryOperator<PostSummaryDto> decorate = decorator(items.stream().map(LibraryItem::post).toList());
            return new LibraryPage(
                    items.stream().map(item -> new LibraryItem(decorate.apply(item.post()), item.at())).toList(), nextCursor);
        }
        return body;
    }

    private UnaryOperator<PostSummaryDto> decorator(List<PostSummaryDto> posts) {
        Map<UUID, PostAuthorDto> authors = extras.authors(posts.stream().map(PostSummaryDto::authorId).distinct().toList());
        return post -> post.with(authors.get(post.authorId()));
    }
}
