package com.manthau.authservice.application.usecase;

import com.manthau.authservice.application.port.out.RefreshTokenPort;
import com.manthau.authservice.domain.model.RefreshTokenRevokeReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class LogoutServiceTest {

    @Mock RefreshTokenPort refreshTokenPort;
    @InjectMocks LogoutService service;

    @Test
    void revokesOnlyTheCurrentSession() {
        UUID userId = UUID.randomUUID();
        UUID currentSession = UUID.randomUUID();

        service.logout(userId, currentSession);

        verify(refreshTokenPort).revokeSession(userId, currentSession, RefreshTokenRevokeReason.LOGOUT);
        verifyNoMoreInteractions(refreshTokenPort);
    }

    @Test
    void legacyAccessTokenWithoutSessionRevokesNothing() {
        service.logout(UUID.randomUUID(), null);

        verifyNoInteractions(refreshTokenPort);
    }
}
