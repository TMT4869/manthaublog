package com.manthau.authservice.application.usecase;

import com.manthau.authservice.application.exception.ApplicationException;
import com.manthau.authservice.application.port.out.RolePort;
import com.manthau.authservice.application.port.out.UserPort;
import com.manthau.authservice.domain.enums.UserRole;
import com.manthau.authservice.domain.model.User;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.UUID;

/** The only place that changes a role after registration. */
@Service
@Slf4j
public class RoleService {

    private final UserPort users;
    private final RolePort roles;
    private final UserEvents events;
    private final String bootstrapAdminEmail;

    RoleService(UserPort users, RolePort roles, UserEvents events,
                @Value("${app.bootstrap-admin-email:}") String bootstrapAdminEmail) {
        this.users = users;
        this.roles = roles;
        this.events = events;
        this.bootstrapAdminEmail = bootstrapAdminEmail.trim().toLowerCase(Locale.ROOT);
    }

    @Transactional
    public User changeRole(UUID actorId, UUID userId, UserRole role) {
        var admins = roles.lockAdmins();
        // The database decides, not the token: the actor may have lost the role a moment ago.
        if (!admins.contains(actorId)) throw ApplicationException.forbidden("Administrator access required");
        User user = users.findById(userId).orElseThrow(() -> ApplicationException.notFound("User not found"));
        if (user.getRole() == role) return user;
        if (user.getRole() == UserRole.ADMIN && admins.size() == 1) {
            throw ApplicationException.conflict("The last administrator cannot be removed");
        }
        return apply(user, role, actorId);
    }

    /**
     * Makes the verified account with BOOTSTRAP_ADMIN_EMAIL the first administrator. Does nothing
     * once there is one, so a restart never gives the role back to somebody who lost it.
     */
    @Transactional
    public User promoteBootstrapAdmin(User user) {
        if (!bootstrapAdminEmail.equalsIgnoreCase(user.getEmail()) || !user.isVerified()
                || user.getRole() == UserRole.ADMIN || !roles.lockAdmins().isEmpty()) {
            return user;
        }
        log.info("Promoting {} to the first administrator (BOOTSTRAP_ADMIN_EMAIL)", user.getId());
        return apply(user, UserRole.ADMIN, null);
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void promoteBootstrapAdminAtStartup() {
        if (!bootstrapAdminEmail.isEmpty()) users.findByEmail(bootstrapAdminEmail).ifPresent(this::promoteBootstrapAdmin);
    }

    private User apply(User user, UserRole role, UUID actorId) {
        UserRole old = user.getRole();
        long version = roles.changeRole(user.getId(), old, role, actorId)
                .orElseThrow(() -> ApplicationException.conflict("The role was changed concurrently, reload and retry"));
        events.roleChanged(user.getId(), role, version);
        // Last, so that little can still fail once old tokens are refused.
        roles.revokeOtherRoles(user.getId(), old, role);
        user.setRole(role);
        return user;
    }
}
