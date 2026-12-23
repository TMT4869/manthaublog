package com.manthau.userservice.feature.author;

import com.manthau.userservice.Containers;
import com.manthau.userservice.EventContract;
import com.manthau.userservice.feature.author.AuthorQueries.PostAuthor;
import com.manthau.userservice.shared.security.UserPrincipal;
import com.manthau.userservice.shared.web.TraceFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** docs/19 step 4: who has a public page, and who may change what on it. */
@SpringBootTest(properties = {"app.posts-count.initial-delay-ms=3600000", "app.outbox.poll-interval-ms=3600000"})
@Import(Containers.class)
@EnabledIfDockerAvailable
class AuthorIntegrationTest {

    @Autowired WebApplicationContext context;
    @Autowired AuthorQueries authors;
    @Autowired JdbcTemplate jdbc;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.update("DELETE FROM user_profiles");
        jdbc.update("DELETE FROM account_roles");
        jdbc.update("DELETE FROM outbox_events");
    }

    /** role null: the account never had another role than READER. */
    private UserPrincipal account(String name, String role, int posts) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO user_profiles (id, username, display_name, name_tag, bio, posts_count, status, created_at, updated_at)
                VALUES (?, ?, ?, 'AAAAAA', 'bio', ?, 'ACTIVE', now(), now())""", id, name, "Name of " + name, posts);
        if (role != null) jdbc.update("INSERT INTO account_roles (user_id, role, version) VALUES (?, ?, 1)", id, role);
        return new UserPrincipal(id, role == null ? "READER" : role);
    }

    private MockHttpServletResponse send(UserPrincipal user, String method, String path, String body) throws Exception {
        var request = request(HttpMethod.valueOf(method), path);
        if (user != null) request.with(authentication(new UsernamePasswordAuthenticationToken(user, null, List.of())));
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(body);
        return mvc.perform(request).andReturn().getResponse();
    }

    private int status(UserPrincipal user, String username) throws Exception {
        return send(user, "GET", "/api/authors/" + username, null).getStatus();
    }

    @Test
    void onlyAuthorsHaveAPublicPage() throws Exception {
        account("reader", null, 0);
        account("former", "READER", 3);
        account("editor", "EDITOR", 0);
        account("author", "AUTHOR", 0);
        account("quiet-admin", "ADMIN", 0);
        account("admin", "ADMIN", 1);
        for (String name : List.of("reader", "former", "editor", "quiet-admin", "nobody")) {
            assertThat(status(null, name)).as(name).isEqualTo(404);
        }
        for (String name : List.of("author", "admin")) assertThat(status(null, name)).as(name).isEqualTo(200);

        String page = send(null, "GET", "/api/authors/author", null).getContentAsString();
        assertThat(page).contains("\"displayName\":\"Name of author\"", "\"bio\":\"bio\"", "\"postsCount\":0")
                .doesNotContain("nameTag", "role", "status", "email");
    }

    @Test
    void theListHasAuthorsWithPublishedPosts() {
        account("zoe", "AUTHOR", 2);
        account("adam", "AUTHOR", 1);
        account("new", "AUTHOR", 0);
        account("former", "READER", 3);
        account("mia", "ADMIN", 1);

        AuthorPage first = authors.list(0, 2);
        assertThat(first.content()).extracting(AuthorDto::username).containsExactly("adam", "mia");
        assertThat(first).extracting(AuthorPage::totalElements, AuthorPage::totalPages, AuthorPage::last)
                .containsExactly(3L, 2, false);
        AuthorPage second = authors.list(1, 2);
        assertThat(second.content()).extracting(AuthorDto::username).containsExactly("zoe");
        assertThat(second.last()).isTrue();
    }

    @Test
    void aBatchLeavesOutAccountsWithoutAPublicPage() throws Exception {
        UUID author = account("author", "AUTHOR", 0).userId();
        UUID former = account("former", "READER", 3).userId();
        String found = send(null, "GET", "/api/authors?ids=" + author + "," + former, null).getContentAsString();
        assertThat(found).startsWith("[").contains(author.toString()).doesNotContain(former.toString());
        assertThat(send(null, "GET", "/api/authors?ids=", null).getContentAsString()).isEqualTo("[]");
        assertThat(send(null, "GET", "/api/authors?ids=x", null).getStatus()).isEqualTo(400);
    }

    @Test
    void onlyAdministratorsSeeABannedAuthor() throws Exception {
        UserPrincipal author = account("author", "AUTHOR", 1);
        UserPrincipal admin = account("admin", "ADMIN", 0);
        jdbc.update("UPDATE user_profiles SET status = 'BANNED' WHERE id = ?", author.userId());

        assertThat(status(null, "author")).isEqualTo(404);
        assertThat(status(author, "author")).isEqualTo(404);
        assertThat(authors.list(0, 20).content()).isEmpty();
        assertThat(send(admin, "GET", "/api/authors/author", null).getContentAsString()).contains("\"banned\":true");
    }

    @Test
    void postsLinkOnlyToAuthorsWithAPage() {
        UserPrincipal author = account("author", "AUTHOR", 1), former = account("former", "READER", 1);
        assertThat(authors.postAuthors(List.of(author.userId(), former.userId(), UUID.randomUUID())))
                .containsExactlyInAnyOrder(
                        new PostAuthor(author.userId(), "author", "Name of author", null),
                        new PostAuthor(former.userId(), null, "Name of former", null));
        assertThat(authors.postAuthors(List.of())).isEmpty();
    }

    @Test
    void anAuthorsEditIsPublicAtOnce() throws Exception {
        UserPrincipal author = account("author", "AUTHOR", 1);
        account("other", "AUTHOR", 1);
        assertThat(send(null, "GET", "/api/authors/author", null).getContentAsString()).contains("\"bio\":\"bio\"");
        assertThat(send(author, "PUT", "/api/users/me", "{\"bio\": \"new bio\", \"website\": \"https://a.example\"}")
                .getStatus()).isEqualTo(200);
        assertThat(send(null, "GET", "/api/authors/author", null).getContentAsString())
                .contains("\"bio\":\"new bio\"", "\"website\":\"https://a.example\"");
        assertThat(send(null, "GET", "/api/authors/other", null).getContentAsString()).contains("\"bio\":\"bio\"");

        // A field can be emptied again.
        assertThat(send(author, "PUT", "/api/users/me", "{\"bio\": \"\", \"website\": \"\", \"avatarUrl\": \"\"}")
                .getStatus()).isEqualTo(200);
        assertThat(send(null, "GET", "/api/authors/author", null).getContentAsString()).contains("\"bio\":\"\"");
    }

    @Test
    void readersAndEditorsOnlyChangeTheirName() throws Exception {
        for (UserPrincipal user : List.of(account("reader", null, 0), account("editor", "EDITOR", 0))) {
            assertThat(send(user, "PUT", "/api/users/me", "{\"displayName\": \"X\", \"bio\": \"hello\"}").getStatus()).isEqualTo(403);
            assertThat(send(user, "PUT", "/api/users/me", "{\"displayName\": \"Name " + user.role() + "\"}").getStatus()).isEqualTo(200);
        }
        assertThat(jdbc.queryForList("SELECT DISTINCT bio FROM user_profiles", String.class)).containsExactly("bio");
        assertThat(send(null, "PUT", "/api/users/me", "{\"displayName\": \"X\"}").getStatus()).isIn(401, 403);
    }

    @Test
    void onlyANewNameIsAnnounced() throws Exception {
        UserPrincipal author = account("author", "AUTHOR", 1);
        send(author, "PUT", "/api/users/me", "{\"displayName\": \"Name of author\", \"nameTag\": \"AAAAAA\", \"bio\": \"b\"}");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Long.class)).isZero();

        MDC.put(TraceFilter.TRACE_ID, "trace");
        send(author, "PUT", "/api/users/me", "{\"displayName\": \"New name\"}");
        MDC.clear();
        String payload = jdbc.queryForObject("SELECT payload FROM outbox_events WHERE event_type = 'user.profile.updated'", String.class);
        EventContract.assertMatches("user.profile.updated", payload);
        assertThat(payload).contains(author.userId().toString());
    }
}
