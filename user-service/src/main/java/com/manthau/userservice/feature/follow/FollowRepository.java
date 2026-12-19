package com.manthau.userservice.feature.follow;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

public interface FollowRepository extends JpaRepository<Follow, Follow.FollowId> {

    boolean existsByIdFollowerIdAndIdFollowingId(UUID followerId, UUID followingId);

    void deleteByIdFollowerIdAndIdFollowingId(UUID followerId, UUID followingId);

    // Get this user's followers.
    @Query("""
        SELECT new com.manthau.userservice.feature.follow.FollowUserResponse(
            u.id, u.username, u.displayName, u.nameTag, u.avatarUrl)
        FROM Follow f
        JOIN UserProfile u ON u.id = f.id.followerId
        WHERE f.id.followingId = :userId
        """)
    Page<FollowUserResponse> findFollowersByUserId(@Param("userId") UUID userId, Pageable pageable);

    // Get the users this user is following.
    @Query("""
        SELECT new com.manthau.userservice.feature.follow.FollowUserResponse(
            u.id, u.username, u.displayName, u.nameTag, u.avatarUrl)
        FROM Follow f
        JOIN UserProfile u ON u.id = f.id.followingId
        WHERE f.id.followerId = :userId
        """)
    Page<FollowUserResponse> findFollowingByUserId(@Param("userId") UUID userId, Pageable pageable);

    /**
     * Keyset pages of follower ids for internal fan-out. Ordered by follower_id so that follows
     * added/removed while paging never shift later pages (no skipped follower).
     */
    @Query("""
        SELECT f.id.followerId FROM Follow f
        WHERE f.id.followingId = :userId
        ORDER BY f.id.followerId
        """)
    java.util.List<UUID> findFirstFollowerIds(@Param("userId") UUID userId, Pageable pageable);

    @Query("""
        SELECT f.id.followerId FROM Follow f
        WHERE f.id.followingId = :userId AND f.id.followerId > :after
        ORDER BY f.id.followerId
        """)
    java.util.List<UUID> findFollowerIdsAfter(@Param("userId") UUID userId, @Param("after") UUID after,
                                             Pageable pageable);

    /** Same keyset paging in the other direction: whom does this user follow? */
    @Query("""
        SELECT f.id.followingId FROM Follow f
        WHERE f.id.followerId = :userId
        ORDER BY f.id.followingId
        """)
    java.util.List<UUID> findFirstFollowingIds(@Param("userId") UUID userId, Pageable pageable);

    @Query("""
        SELECT f.id.followingId FROM Follow f
        WHERE f.id.followerId = :userId AND f.id.followingId > :after
        ORDER BY f.id.followingId
        """)
    java.util.List<UUID> findFollowingIdsAfter(@Param("userId") UUID userId, @Param("after") UUID after,
                                              Pageable pageable);
}
