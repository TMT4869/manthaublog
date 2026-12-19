package com.manthau.authservice.application.usecase;

import com.manthau.authservice.application.port.in.LogoutUseCase;
import com.manthau.authservice.application.port.out.RefreshTokenPort;
import com.manthau.authservice.domain.model.RefreshTokenRevokeReason;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class LogoutService implements LogoutUseCase {

    private final RefreshTokenPort refreshTokenPort;

    @Override
    @Transactional
    public void logout(UUID userId, UUID sessionId) {
        if (sessionId == null) {
            // Access token issued before session ids existed: we cannot tell which session it is,
            // and revoking every session would break the "current session only" policy.
            log.debug("Logout without session id for user {}; nothing revoked server-side", userId);
            return;
        }
        refreshTokenPort.revokeSession(userId, sessionId, RefreshTokenRevokeReason.LOGOUT);
    }
}
