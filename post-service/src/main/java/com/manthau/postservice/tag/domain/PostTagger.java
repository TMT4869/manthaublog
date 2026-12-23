package com.manthau.postservice.tag.domain;

import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.shared.exception.BadRequestException;
import com.manthau.postservice.shared.util.SlugUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/** Gives a post the tags its author typed, creating those that do not exist yet. */
@Component
@RequiredArgsConstructor
public class PostTagger {

    private final TagRepository tags;

    /** Call it before changing other fields of a managed post: its queries flush. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void setTags(Post post, List<String> names) {
        // Sorted, so posts saved at the same time create shared tags in the same order.
        Map<String, String> wanted = new TreeMap<>();
        for (String typed : names == null ? List.<String>of() : names) {
            String name = typed.strip().replaceFirst("^#+\\s*", "").replaceAll("\\s+", " ");
            String slug = slug(name);
            if (slug.isEmpty()) throw new BadRequestException("Not a usable tag: " + typed);
            wanted.putIfAbsent(slug, name);
        }
        wanted.forEach((slug, name) -> tags.createIfMissing(UUID.randomUUID(), name, slug));

        post.getPostTags().removeIf(pt -> wanted.remove(pt.getTag().getSlug()) == null);
        if (wanted.isEmpty()) return;
        for (Tag tag : tags.findBySlugIn(wanted.keySet())) {
            post.getPostTags().add(new PostTag(new PostTagId(post.getId(), tag.getId()), post, tag));
        }
    }

    /** C, C++ and C# are different tags. */
    private static String slug(String name) {
        return SlugUtils.slugify(name.replace("+", "p").replace("#", "sharp"));
    }
}
