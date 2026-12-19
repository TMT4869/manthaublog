package com.manthau.postservice.post.domain;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface PostRepository extends JpaRepository<Post, UUID> {

    Optional<Post> findBySlug(String slug);

    boolean existsBySlug(String slug);

    Page<Post> findByStatus(PostStatus status, Pageable pageable);

    Page<Post> findByStatusAndLanguage(PostStatus status, String language, Pageable pageable);

    @Query("SELECT p FROM Post p WHERE p.status = :status AND (:language IS NULL OR p.language = :language) AND (:authorId IS NULL OR p.authorId = :authorId) AND (:categorySlug IS NULL OR p.category.slug = :categorySlug)")
    Page<Post> findPublished(PostStatus status, String language, UUID authorId, String categorySlug, Pageable pageable);

    @Query("SELECT p FROM Post p JOIN p.postTags pt WHERE pt.tag.slug = :tagSlug AND p.status = 'published' ORDER BY p.publishedAt DESC")
    Page<Post> findByTagSlug(String tagSlug, Pageable pageable);

    @Query("SELECT p FROM Post p WHERE p.category.slug = :categorySlug AND p.status = :status")
    Page<Post> findByCategorySlug(String categorySlug, PostStatus status, Pageable pageable);

    boolean existsByCategorySlug(String categorySlug);

    /**
     * Published posts of the given authors, newest first. {@code authorIds} is a PostgreSQL array
     * literal ({@code {id1,id2}}): one bind parameter however many authors are followed.
     */
    @Query(value = """
            SELECT * FROM posts
            WHERE author_id = ANY (CAST(:authorIds AS uuid[])) AND status = 'published'
            ORDER BY published_at DESC, id DESC
            """,
            countQuery = """
            SELECT count(*) FROM posts
            WHERE author_id = ANY (CAST(:authorIds AS uuid[])) AND status = 'published'
            """,
            nativeQuery = true)
    Page<Post> findFeedForAuthors(@Param("authorIds") String authorIds, Pageable pageable);

    @Query("""
            SELECT new com.manthau.postservice.post.domain.PublicationState(p.id, p.authorId, p.status, p.version)
            FROM Post p WHERE p.id = :id
            """)
    Optional<PublicationState> findState(@Param("id") UUID id);

    /** Keyset page over every post, for consumers that rebuild their own read model. */
    @Query("""
            SELECT new com.manthau.postservice.post.domain.PublicationState(p.id, p.authorId, p.status, p.version)
            FROM Post p WHERE p.id > :after ORDER BY p.id
            """)
    java.util.List<PublicationState> findStatesAfter(@Param("after") UUID after, Pageable pageable);

    @Query("""
            SELECT new com.manthau.postservice.post.domain.PublicationState(p.id, p.authorId, p.status, p.version)
            FROM Post p ORDER BY p.id
            """)
    java.util.List<PublicationState> findFirstStates(Pageable pageable);

    /**
     * Touches only view_count, so it can neither overwrite a concurrent status change nor bump the
     * moderation version. Totals are cumulative: a late, smaller total is ignored.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE posts SET view_count = :total
            WHERE id = :id AND COALESCE(view_count, 0) < :total
            """, nativeQuery = true)
    int raiseViewCount(@Param("id") UUID id, @Param("total") long total);

    // ---- Conditional state transitions ----
    // Each UPDATE only matches while the post is still in the expected state. Under concurrent
    // requests PostgreSQL re-checks the WHERE clause after the row lock is released, so exactly
    // one caller gets 1 row; the others get 0 and must report a conflict.
    // Bulk updates bypass @Version, so each one bumps p.version itself.

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Post p SET p.status = com.manthau.postservice.post.domain.PostStatus.published,
                   p.reviewedAt = :now, p.reviewedBy = :adminId, p.publishedAt = :now, p.updatedAt = :now,
                   p.version = p.version + 1
            WHERE p.id = :id AND p.status = com.manthau.postservice.post.domain.PostStatus.pending_review
              AND (:version IS NULL OR p.version = :version)
            """)
    int approveIfPending(@Param("id") UUID id, @Param("version") Long version,
                         @Param("adminId") UUID adminId, @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Post p SET p.status = com.manthau.postservice.post.domain.PostStatus.rejected,
                   p.reviewedAt = :now, p.reviewedBy = :adminId, p.rejectionReason = :reason, p.updatedAt = :now,
                   p.version = p.version + 1
            WHERE p.id = :id AND p.status = com.manthau.postservice.post.domain.PostStatus.pending_review
              AND (:version IS NULL OR p.version = :version)
            """)
    int rejectIfPending(@Param("id") UUID id, @Param("version") Long version, @Param("adminId") UUID adminId,
                        @Param("reason") String reason, @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Post p SET p.status = com.manthau.postservice.post.domain.PostStatus.archived, p.updatedAt = :now,
                   p.version = p.version + 1
            WHERE p.id = :id AND p.authorId = :authorId
              AND p.status = com.manthau.postservice.post.domain.PostStatus.published
            """)
    int archiveIfPublished(@Param("id") UUID id, @Param("authorId") UUID authorId, @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Post p SET p.status = com.manthau.postservice.post.domain.PostStatus.pending_review,
                   p.submittedAt = :now, p.rejectionReason = null, p.updatedAt = :now,
                   p.version = p.version + 1
            WHERE p.id = :id AND p.authorId = :authorId AND p.status IN :from
            """)
    int submitIfAllowed(@Param("id") UUID id, @Param("authorId") UUID authorId,
                        @Param("from") java.util.Collection<PostStatus> from, @Param("now") Instant now);

    /** Another post whose content is the same ignoring case and whitespace (see V4 migration). */
    interface DuplicatePost {
        UUID getId();
        String getTitle();
        String getSlug();
        String getStatus();
    }

    @Query(value = """
            SELECT o.id, o.title, o.slug, o.status
            FROM posts p JOIN posts o ON o.content_fingerprint = p.content_fingerprint AND o.id <> p.id
            WHERE p.id = :id
            ORDER BY o.created_at
            LIMIT :limit
            """, nativeQuery = true)
    java.util.List<DuplicatePost> findSameContent(@Param("id") UUID id, @Param("limit") int limit);
}
