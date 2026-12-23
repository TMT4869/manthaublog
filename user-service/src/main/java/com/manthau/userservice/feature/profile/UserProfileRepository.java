package com.manthau.userservice.feature.profile;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface UserProfileRepository extends JpaRepository<UserProfile, UUID> {

    boolean existsByUsername(String username);

    boolean existsByDisplayNameAndNameTag(String displayName, String nameTag);

    boolean existsByDisplayNameAndNameTagAndIdNot(String displayName, String nameTag, UUID id);
}
