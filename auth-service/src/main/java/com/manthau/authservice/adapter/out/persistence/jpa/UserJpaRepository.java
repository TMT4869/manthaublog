package com.manthau.authservice.adapter.out.persistence.jpa;

import com.manthau.authservice.adapter.out.persistence.entity.UserAuthEntity;
import com.manthau.authservice.domain.enums.AuthProvider;
import com.manthau.authservice.domain.enums.UserRole;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

import java.util.Optional;
import java.util.UUID;

public interface UserJpaRepository extends JpaRepository<UserAuthEntity, UUID> {
    Optional<UserAuthEntity> findByEmail(String email);
    Optional<UserAuthEntity> findByUsername(String username);
    boolean existsByEmail(String email);
    boolean existsByUsername(String username);
    Optional<UserAuthEntity> findByProviderAndProviderId(AuthProvider provider, String providerId);

    @Query("SELECT u.id FROM UserAuthEntity u WHERE u.role IN :roles")
    List<UUID> findIdsByRoleIn(@Param("roles") Collection<UserRole> roles);
}
