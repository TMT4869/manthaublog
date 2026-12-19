package com.manthau.commentservice.comment.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public interface CommentRepository extends JpaRepository<Comment, UUID> {
    List<Comment> findByPostIdOrderByCreatedAtAsc(UUID postId);

    @Query(value = """
            SELECT * FROM comments
            WHERE post_id = :postId AND parent_id IS NULL AND (created_at, id) > (:createdAt, :id)
            ORDER BY created_at, id LIMIT :limit
            """, nativeQuery = true)
    List<Comment> findRootsAfter(@Param("postId") UUID postId, @Param("createdAt") LocalDateTime createdAt,
                                 @Param("id") UUID id, @Param("limit") int limit);

    @Query(value = """
            SELECT * FROM comments
            WHERE parent_id = :parentId AND (created_at, id) > (:createdAt, :id)
            ORDER BY created_at, id LIMIT :limit
            """, nativeQuery = true)
    List<Comment> findRepliesAfter(@Param("parentId") UUID parentId, @Param("createdAt") LocalDateTime createdAt,
                                   @Param("id") UUID id, @Param("limit") int limit);

    interface ReplyCount {
        UUID getParentId();
        long getTotal();
    }

    @Query("SELECT c.parentId AS parentId, count(c) AS total FROM Comment c WHERE c.parentId IN :ids GROUP BY c.parentId")
    List<ReplyCount> countReplies(@Param("ids") List<UUID> ids);
}
