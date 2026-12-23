package com.manthau.postservice.tag.domain;

import com.manthau.postservice.tag.list.TagCount;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface TagRepository extends JpaRepository<Tag, UUID> {

    List<Tag> findBySlugIn(Collection<String> slugs);

    /** Two posts may introduce the same tag at the same time. */
    @Modifying
    @Query(value = "INSERT INTO tags (id, name, slug, created_at) VALUES (:id, :name, :slug, now()) ON CONFLICT DO NOTHING",
            nativeQuery = true)
    void createIfMissing(UUID id, String name, String slug);

    /** Tags of public posts only: a draft must not give away what it is about. */
    @Query("""
            SELECT new com.manthau.postservice.tag.list.TagCount(t.name, t.slug, COUNT(p))
            FROM PostTag pt JOIN pt.tag t JOIN pt.post p
            WHERE p.status = 'published'
            GROUP BY t.id, t.name, t.slug
            ORDER BY COUNT(p) DESC, t.name
            """)
    List<TagCount> findMostUsed(Limit limit);
}
