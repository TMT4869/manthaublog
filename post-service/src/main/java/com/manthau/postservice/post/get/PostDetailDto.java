package com.manthau.postservice.post.get;

import com.manthau.postservice.category.dto.CategorySummaryDto;
import com.manthau.postservice.post.decorate.PostAuthorDto;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostStatus;
import com.manthau.postservice.tag.domain.TagDto;
import com.manthau.postservice.post.list.PostSummaryDto;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record PostDetailDto(
        UUID id,
        long version,
        UUID authorId,
        String title,
        String slug,
        String content,
        String contentHtml,
        String excerpt,
        String coverImageUrl,
        String language,
        List<Map<String, Object>> toc,
        PostStatus status,
        int readingTimeMinutes,
        long viewCount,
        CategorySummaryDto category,
        List<TagDto> tags,
        Instant publishedAt,
        Instant createdAt,
        Instant updatedAt,
        String rejectionReason,
        // Owned by user-service; filled in just before the response is written.
        PostAuthorDto author
) {
    public PostDetailDto with(PostAuthorDto author) {
        return new PostDetailDto(
                id, version, authorId, title, slug, content, contentHtml, excerpt, coverImageUrl,
                language, toc, status, readingTimeMinutes, viewCount, category, tags,
                publishedAt, createdAt, updatedAt, rejectionReason, author);
    }

    public static PostDetailDto from(Post post) {
        return new PostDetailDto(
                post.getId(), post.getVersion(), post.getAuthorId(), post.getTitle(), post.getSlug(),
                post.getContent(), post.getContentHtml(), post.getExcerpt(),
                post.getCoverImageUrl(), post.getLanguage(), post.getToc(),
                post.getStatus(), post.getReadingTimeMinutes(), post.getViewCount(),
                CategorySummaryDto.from(post.getCategory()), TagDto.of(post),
                post.getPublishedAt(), post.getCreatedAt(), post.getUpdatedAt(),
                PostSummaryDto.rejectionReason(post), null
        );
    }
}
