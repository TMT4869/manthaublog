package com.manthau.postservice.post.list;

import com.manthau.postservice.category.dto.CategorySummaryDto;
import com.manthau.postservice.post.decorate.PostAuthorDto;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostStatus;
import com.manthau.postservice.tag.domain.TagDto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record PostSummaryDto(
        UUID id,
        long version,
        UUID authorId,
        String title,
        String slug,
        String excerpt,
        String coverImageUrl,
        String language,
        PostStatus status,
        int readingTimeMinutes,
        long viewCount,
        CategorySummaryDto category,
        List<TagDto> tags,
        Instant publishedAt,
        // Set while the author still has to act on it
        String rejectionReason,
        // Owned by user-service; filled in just before the response is written.
        PostAuthorDto author
) {
    public PostSummaryDto with(PostAuthorDto author) {
        return new PostSummaryDto(
                id, version, authorId, title, slug, excerpt, coverImageUrl, language, status,
                readingTimeMinutes, viewCount, category, tags, publishedAt,
                rejectionReason, author);
    }

    public static String rejectionReason(Post post) {
        return post.getStatus() == PostStatus.rejected ? post.getRejectionReason() : null;
    }

    public static PostSummaryDto from(Post post) {
        return new PostSummaryDto(
                post.getId(), post.getVersion(), post.getAuthorId(), post.getTitle(), post.getSlug(),
                post.getExcerpt(), post.getCoverImageUrl(), post.getLanguage(),
                post.getStatus(), post.getReadingTimeMinutes(), post.getViewCount(),
                CategorySummaryDto.from(post.getCategory()), TagDto.of(post), post.getPublishedAt(),
                rejectionReason(post), null
        );
    }
}
