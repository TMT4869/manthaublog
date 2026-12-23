package com.manthau.authservice.application.port.out;

import com.manthau.authservice.domain.enums.UserRole;

import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

public interface RolePort {

    /** Locks every administrator until the transaction ends, so role changes run one at a time. */
    Set<UUID> lockAdmins();

    /** Stores the role and its audit row; returns the change number, empty if the role is no longer {@code from}. */
    OptionalLong changeRole(UUID userId, UserRole from, UserRole to, UUID changedBy);

    /** Makes the gateway refuse access tokens that carry any other role. Undone if the transaction fails. */
    void revokeOtherRoles(UUID userId, UserRole from, UserRole to);
}
