package com.manthau.postservice.tag.domain;

import com.manthau.postservice.post.domain.Post;

import java.util.Comparator;
import java.util.List;

public record TagDto(String name, String slug) {

    public static List<TagDto> of(Post post) {
        return post.getPostTags().stream()
                .map(pt -> new TagDto(pt.getTag().getName(), pt.getTag().getSlug()))
                .sorted(Comparator.comparing(TagDto::name))
                .toList();
    }
}
