package com.manthau.authservice;

import com.manthau.authservice.application.dto.RegisterCommand;
import com.manthau.authservice.application.exception.ApplicationException;
import com.manthau.authservice.application.port.out.EmailVerificationPort;
import com.manthau.authservice.application.usecase.OAuthLoginService;
import com.manthau.authservice.application.usecase.RefreshService;
import com.manthau.authservice.application.usecase.RegisterService;
import com.manthau.authservice.application.usecase.RoleService;
import com.manthau.authservice.application.usecase.VerifyEmailService;
import com.manthau.authservice.domain.enums.AuthProvider;
import com.manthau.authservice.domain.enums.UserRole;
import com.manthau.authservice.domain.model.User;
import com.manthau.authservice.infrastructure.scheduler.OutboxPublisherScheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** docs/19 step 1: who gets which role, who may change it, and what other services learn about it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.security.oauth2.client.registration.google.client-id=test",
        "spring.security.oauth2.client.registration.google.client-secret=test",
        "spring.security.oauth2.client.registration.github.client-id=test",
        "spring.security.oauth2.client.registration.github.client-secret=test",
        "app.outbox.poll-interval-ms=3600000",
        "app.bootstrap-admin-email=Owner@Example.com"
})
@Import(Containers.class)
@EnabledIfDockerAvailable
class RoleIntegrationTest {

    @LocalServerPort int port;
    @Autowired RegisterService register;
    @Autowired RefreshService refresh;
    @Autowired VerifyEmailService verifyEmail;
    @Autowired OAuthLoginService oauth;
    @Autowired RoleService roles;
    @Autowired OutboxPublisherScheduler publisher;
    @Autowired RabbitTemplate rabbit;
    @Autowired StringRedisTemplate redis;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ObjectMapper mapper;
    @MockitoBean EmailVerificationPort email;

    record Account(UUID id, String name, String token, String refreshToken) {}

    @BeforeEach
    void cleanDatabase() {
        when(email.createToken(any())).thenReturn("t");
        jdbc.execute("TRUNCATE users_auth, role_changes, refresh_tokens, outbox_events");
    }

    private Account account(String prefix) {
        String name = prefix + UUID.randomUUID().toString().substring(0, 8);
        return account(name, name + "@example.com");
    }

    private Account account(String name, String address) {
        var tokens = register.register(new RegisterCommand(name, address, "Secret-123456", "Name"));
        return new Account(jdbc.queryForObject("SELECT id FROM users_auth WHERE username = ?", UUID.class, name),
                name, tokens.accessToken(), tokens.refreshToken());
    }

    private Account admin() {
        Account a = account("admin");
        jdbc.update("UPDATE users_auth SET role = 'ADMIN' WHERE id = ?", a.id);
        return new Account(a.id, a.name, refresh.refresh(a.refreshToken).accessToken(), null);
    }

    private String role(UUID id) {
        return jdbc.queryForObject("SELECT role FROM users_auth WHERE id = ?", String.class, id);
    }

    private HttpResponse<String> call(String method, String path, String token, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void registrationIsAReaderWhateverTheClientSends() throws Exception {
        var response = call("POST", "/auth/register", null, """
                {"username": "eve", "email": "eve@example.com", "password": "Secret-123456", "role": "ADMIN"}""");
        assertThat(response.statusCode()).isEqualTo(201);
        String token = mapper.readTree(response.body()).get("accessToken").stringValue();
        var me = mapper.readTree(call("GET", "/api/me", token, null).body());
        assertThat(me.get("username").stringValue()).isEqualTo("eve");
        assertThat(me.get("role").stringValue()).isEqualTo("READER");
        assertThat(me.get("capabilities").toString()).isEqualTo("[\"library\"]");
        assertThat(call("GET", "/api/me", null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void onlyAdministratorsManageAccounts() throws Exception {
        Account admin = admin(), reader = account("reader"), editor = account("editor");
        roles.changeRole(admin.id, editor.id, UserRole.EDITOR);
        String editorToken = refresh.refresh(editor.refreshToken).accessToken();
        String target = "/api/admin/users/" + reader.id + "/role";
        for (String token : List.of(reader.token, editorToken)) {
            assertThat(call("GET", "/api/admin/users", token, null).statusCode()).isEqualTo(403);
            assertThat(call("PATCH", target, token, "{\"role\":\"AUTHOR\"}").statusCode()).isEqualTo(403);
        }
        assertThat(call("PATCH", target, null, "{\"role\":\"AUTHOR\"}").statusCode()).isEqualTo(401);
        assertThat(call("PATCH", target, admin.token, "{\"role\":\"SUPER_ADMIN\"}").statusCode()).isEqualTo(400);
        assertThat(call("PATCH", target, admin.token, "{}").statusCode()).isEqualTo(400);
        assertThat(call("PATCH", "/api/admin/users/" + UUID.randomUUID() + "/role", admin.token,
                "{\"role\":\"AUTHOR\"}").statusCode()).isEqualTo(404);
        assertThat(role(reader.id)).isEqualTo("READER");

        var changed = call("PATCH", target, admin.token, "{\"role\":\"AUTHOR\"}");
        assertThat(changed.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(changed.body()).get("role").stringValue()).isEqualTo("AUTHOR");
        assertThat(jdbc.queryForMap("SELECT changed_by, old_role, new_role FROM role_changes WHERE user_id = ?", reader.id))
                .containsEntry("changed_by", admin.id).containsEntry("old_role", "READER").containsEntry("new_role", "AUTHOR");
    }

    @Test
    void aTokenOfAFormerAdministratorChangesNothing() throws Exception {
        Account admin = admin(), other = admin(), reader = account("reader");
        roles.changeRole(other.id, admin.id, UserRole.READER);
        assertThat(call("PATCH", "/api/admin/users/" + reader.id + "/role", admin.token,
                "{\"role\":\"ADMIN\"}").statusCode()).isEqualTo(403);
        assertThat(role(reader.id)).isEqualTo("READER");
    }

    @Test
    void searchMatchesNameOrEmailLiterally() throws Exception {
        Account admin = admin();
        account("under_score", "one@example.com");
        account("underxscore", "two@example.com");
        var page = mapper.readTree(call("GET", "/api/admin/users?query=UNDER_", admin.token, null).body());
        assertThat(page.get("totalElements").intValue()).isEqualTo(1);
        assertThat(page.get("content").get(0).get("username").stringValue()).isEqualTo("under_score");
        page = mapper.readTree(call("GET", "/api/admin/users?query=two%40&size=1", admin.token, null).body());
        assertThat(page.get("content").get(0).get("username").stringValue()).isEqualTo("underxscore");
        page = mapper.readTree(call("GET", "/api/admin/users?size=2", admin.token, null).body());
        assertThat(page.get("totalElements").intValue()).isEqualTo(3);
        assertThat(page.get("last").booleanValue()).isFalse();
    }

    @Test
    void theGatewayLearnsTheCurrentRoleAndARefreshCarriesIt() {
        Account admin = admin(), user = account("user");
        assertThat(redis.opsForValue().get("auth:role:" + user.id)).isNull();
        roles.changeRole(admin.id, user.id, UserRole.AUTHOR);
        assertThat(redis.opsForValue().get("auth:role:" + user.id)).isEqualTo("AUTHOR");
        assertThat(redis.getExpire("auth:role:" + user.id)).isBetween(900L, 960L);
        String token = refresh.refresh(user.refreshToken).accessToken();
        assertThat(new String(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[1]))).contains("\"role\":\"AUTHOR\"");
        roles.changeRole(admin.id, user.id, UserRole.READER);
        assertThat(redis.opsForValue().get("auth:role:" + user.id)).isEqualTo("READER");
    }

    @Test
    void aRolledBackChangeLeavesOldTokensValid() {
        Account admin = admin(), user = account("user");
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            roles.changeRole(admin.id, user.id, UserRole.AUTHOR);
            tx.setRollbackOnly();
        });
        assertThat(role(user.id)).isEqualTo("READER");
        assertThat(redis.opsForValue().get("auth:role:" + user.id)).isEqualTo("READER");
    }

    @Test
    void twoAdministratorsDemotingEachOtherLeaveOne() throws Exception {
        Account a = admin(), b = admin();
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<User> first = () -> roles.changeRole(a.id, b.id, UserRole.READER);
            Callable<User> second = () -> roles.changeRole(b.id, a.id, UserRole.READER);
            List<Throwable> failures = new ArrayList<>();
            for (Future<User> f : pool.invokeAll(List.of(first, second))) {
                try {
                    f.get();
                } catch (java.util.concurrent.ExecutionException e) {
                    failures.add(e.getCause());
                }
            }
            assertThat(failures).hasSize(1).first().isInstanceOf(ApplicationException.class);
        }
        UUID left = jdbc.queryForObject("SELECT id FROM users_auth WHERE role = 'ADMIN'", UUID.class);
        assertThatThrownBy(() -> roles.changeRole(left, left, UserRole.READER)).hasMessageContaining("last administrator");
        assertThat(role(left)).isEqualTo("ADMIN");
    }

    @Test
    void theOwnerBecomesTheFirstAdministratorOnceVerified() {
        Account owner = account("owner", "owner@example.com");
        roles.promoteBootstrapAdminAtStartup();
        assertThat(role(owner.id)).isEqualTo("READER");

        when(email.consumeToken("link")).thenReturn(Optional.of(owner.id));
        verifyEmail.verify("link");
        assertThat(role(owner.id)).isEqualTo("ADMIN");
        assertThat(jdbc.queryForObject("SELECT is_verified FROM users_auth WHERE id = ?", Boolean.class, owner.id)).isTrue();

        // Demoted later: a restart does not bring the role back.
        Account next = account("next");
        roles.changeRole(owner.id, next.id, UserRole.ADMIN);
        roles.changeRole(next.id, owner.id, UserRole.READER);
        roles.promoteBootstrapAdminAtStartup();
        assertThat(role(owner.id)).isEqualTo("READER");
    }

    @Test
    void theFirstOAuthSignInRegistersAReaderAndLaterOnesKeepTheAccount() {
        account("jane_doe");
        jdbc.update("UPDATE users_auth SET username = 'jane_doe'");
        User user = oauth.login(AuthProvider.GOOGLE, "g-1", "Jane.Doe@Gmail.com", "Jane Doe");
        assertThat(user.getRole()).isEqualTo(UserRole.READER);
        assertThat(user.getUsername()).startsWith("jane_doe_");
        assertThat(jdbc.queryForObject("SELECT payload ->> 'displayName' FROM outbox_events WHERE aggregate_id = ?",
                String.class, user.getId())).isEqualTo("Jane Doe");

        roles.changeRole(admin().id, user.getId(), UserRole.AUTHOR);
        User again = oauth.login(AuthProvider.GOOGLE, "g-1", "jane.doe@gmail.com", "Jane Doe");
        assertThat(again.getId()).isEqualTo(user.getId());
        assertThat(again.getRole()).isEqualTo(UserRole.AUTHOR);
    }

    @Test
    void theOwnerMaySignInWithGoogleFirst() {
        User owner = oauth.login(AuthProvider.GOOGLE, "g-2", "owner@example.com", null);
        assertThat(owner.getRole()).isEqualTo(UserRole.ADMIN);
        assertThat(role(owner.getId())).isEqualTo("ADMIN");
    }

    @Test
    void aRoleChangeReachesItsQueue() {
        Account admin = admin(), user = account("user");
        jdbc.update("UPDATE outbox_events SET published_at = now()");
        while (rabbit.receive("user.role.changed.queue") != null) { /* from other tests */ }
        try (var _ = org.slf4j.MDC.putCloseable("traceId", "trace-1")) {
            roles.changeRole(admin.id, user.id, UserRole.AUTHOR);
        }
        roles.changeRole(admin.id, user.id, UserRole.AUTHOR); // no change, no event
        publisher.publishPending();
        Message message = rabbit.receive("user.role.changed.queue", 5000);
        assertThat(message).isNotNull();
        EventContract.assertMatches("user.role.changed", new String(message.getBody()));
        assertThat(rabbit.receive("user.role.changed.queue", 300)).isNull();
    }
}
