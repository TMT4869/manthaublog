package com.manthau.authservice.adapter.in.web;

import com.manthau.authservice.application.port.out.UserPort;
import com.manthau.authservice.application.usecase.RoleService;
import com.manthau.authservice.domain.enums.UserRole;
import com.manthau.authservice.domain.model.User;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** Accounts and roles, for ADMIN only (SecurityConfig, and again in RoleService). */
@RestController
@RequestMapping("/api/admin/users")
@RequiredArgsConstructor
public class AdminUserController {

    private final UserPort users;
    private final RoleService roles;

    public record AccountDto(UUID id, String username, String email, UserRole role, boolean verified, Instant createdAt) {
        static AccountDto from(User u) {
            return new AccountDto(u.getId(), u.getUsername(), u.getEmail(), u.getRole(), u.isVerified(),
                    u.getCreatedAt().toInstant(ZoneOffset.UTC));
        }
    }

    public record AccountPage(List<AccountDto> content, int page, int size, long totalElements, int totalPages, boolean last) {}

    public record RoleRequest(@NotNull(message = "role is required") UserRole role) {}

    @GetMapping
    AccountPage search(@RequestParam(defaultValue = "") String query,
                       @RequestParam(defaultValue = "0") int page,
                       @RequestParam(defaultValue = "20") int size) {
        Page<User> found = users.search(query.trim(), Math.max(page, 0), Math.clamp(size, 1, 100));
        return new AccountPage(found.map(AccountDto::from).getContent(), found.getNumber(), found.getSize(),
                found.getTotalElements(), found.getTotalPages(), found.isLast());
    }

    @PatchMapping("/{id}/role")
    AccountDto changeRole(@AuthenticationPrincipal String actorId, @PathVariable UUID id,
                          @Valid @RequestBody RoleRequest request) {
        return AccountDto.from(roles.changeRole(UUID.fromString(actorId), id, request.role()));
    }
}
