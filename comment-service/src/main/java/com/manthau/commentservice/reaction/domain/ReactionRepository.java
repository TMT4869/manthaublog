package com.manthau.commentservice.reaction.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Set;
import java.util.UUID;

public interface ReactionRepository extends JpaRepository<Reaction, ReactionId> {
    @Modifying
    @Query(value = """
            INSERT INTO reactions (user_id, target_id, target_type, type, created_at)
            SELECT :userId, c.id, 'comment', :type, timezone('UTC', CURRENT_TIMESTAMP)
            FROM comments c
            WHERE c.id = :commentId AND NOT c.is_deleted
            ON CONFLICT (user_id, target_id, target_type) DO UPDATE SET type = EXCLUDED.type
            """, nativeQuery = true)
    int setCommentVote(@Param("commentId") UUID commentId, @Param("userId") UUID userId,
                       @Param("type") String type);

    @Modifying
    @Query("delete from Reaction r where r.id = :id and r.type in :types")
    void clearCommentVote(@Param("id") ReactionId id, @Param("types") Set<ReactionType> types);

    @Query("""
            select r from Reaction r
            where r.id.userId = :userId and r.id.targetType = :targetType and r.type in :types
              and r.id.targetId in (select c.id from Comment c where c.postId = :postId and c.deleted = false)
            """)
    List<Reaction> findCommentVotes(@Param("postId") UUID postId, @Param("userId") UUID userId,
                                    @Param("targetType") TargetType targetType, @Param("types") Set<ReactionType> types);

    /** Votes of one user on exactly the given comments. */
    @Query("""
            select r from Reaction r
            where r.id.userId = :userId and r.id.targetType = :targetType and r.type in :types
              and r.id.targetId in :commentIds
            """)
    List<Reaction> findVotesOn(@Param("commentIds") List<UUID> commentIds, @Param("userId") UUID userId,
                               @Param("targetType") TargetType targetType, @Param("types") Set<ReactionType> types);
}
