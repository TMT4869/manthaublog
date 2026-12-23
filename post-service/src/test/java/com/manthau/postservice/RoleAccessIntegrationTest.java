package com.manthau.postservice;

import com.manthau.postservice.category.domain.Category;
import com.manthau.postservice.category.domain.CategoryRepository;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.domain.PostStatus;
import com.manthau.postservice.shared.security.UserPrincipal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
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

/** docs/19 step 1, at the HTTP boundary of this service: what each role may do with posts. */
@SpringBootTest(properties = "app.outbox.poll-interval-ms=3600000")
@Import(Containers.class)
@EnabledIfDockerAvailable
class RoleAccessIntegrationTest {

    private static final String NEW_POST = """
            {"title": "Title", "content": "Some text", "categorySlug": "roles", "language": "en"}""";

    @Autowired WebApplicationContext context;
    @Autowired PostRepository posts;
    @Autowired CategoryRepository categories;
    MockMvc mvc;
    Category category;

    final UserPrincipal reader = new UserPrincipal(UUID.randomUUID(), "READER");
    final UserPrincipal author = new UserPrincipal(UUID.randomUUID(), "AUTHOR");
    final UserPrincipal editor = new UserPrincipal(UUID.randomUUID(), "EDITOR");
    final UserPrincipal admin = new UserPrincipal(UUID.randomUUID(), "ADMIN");

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        category = categories.findBySlug("roles").orElseGet(() ->
                categories.saveAndFlush(Category.builder().name("Roles").slug("roles").build()));
    }

    private int call(UserPrincipal user, String method, String path, String body) throws Exception {
        return send(user, method, path, body).getStatus();
    }

    private String body(UserPrincipal user, String path) throws Exception {
        return send(user, "GET", path, null).getContentAsString();
    }

    private MockHttpServletResponse send(UserPrincipal user, String method, String path, String body) throws Exception {
        var request = request(HttpMethod.valueOf(method), path).with(authentication(new UsernamePasswordAuthenticationToken(
                user, null, List.of(new SimpleGrantedAuthority("ROLE_" + user.role())))));
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(body);
        return mvc.perform(request).andReturn().getResponse();
    }

    private Post post(UserPrincipal owner, PostStatus status) {
        String slug = "r-" + UUID.randomUUID();
        return posts.saveAndFlush(Post.builder().authorId(owner.userId()).title(slug).slug(slug).content("text")
                .language("en").category(category).status(status).readingTimeMinutes((short) 1).build());
    }

    @Test
    void onlyAuthorsAndAdministratorsWrite() throws Exception {
        for (UserPrincipal user : List.of(reader, editor)) {
            // Even for a post they own from the time they were an author.
            String own = "/api/posts/" + post(user, PostStatus.draft).getId();
            assertThat(call(user, "POST", "/api/posts", NEW_POST)).isEqualTo(403);
            assertThat(call(user, "PUT", own, NEW_POST)).isEqualTo(403);
            assertThat(call(user, "POST", own + "/submit", null)).isEqualTo(403);
            assertThat(call(user, "DELETE", own, null)).isEqualTo(403);
            assertThat(call(user, "GET", "/api/posts/mine", null)).isEqualTo(403);
        }
        for (UserPrincipal user : List.of(author, admin)) {
            assertThat(call(user, "POST", "/api/posts", NEW_POST)).isEqualTo(201);
            assertThat(call(user, "GET", "/api/posts/mine", null)).isEqualTo(200);
        }
        assertThat(call(admin, "PUT", "/api/posts/" + post(author, PostStatus.draft).getId(), NEW_POST)).isEqualTo(403);
    }

    @Test
    void authorsDeleteTheirOwnUnseenPosts() throws Exception {
        for (PostStatus status : List.of(PostStatus.draft, PostStatus.rejected)) {
            Post post = post(author, status);
            String path = "/api/posts/" + post.getId();
            assertThat(call(admin, "DELETE", path, null)).isEqualTo(403);
            assertThat(call(author, "DELETE", path, null)).isEqualTo(204);
            assertThat(posts.existsById(post.getId())).isFalse();
            assertThat(call(author, "DELETE", path, null)).isEqualTo(404);
        }
        assertThat(call(author, "DELETE", "/api/posts/" + post(author, PostStatus.pending_review).getId(), null)).isEqualTo(400);
        Post published = post(author, PostStatus.published);
        assertThat(call(author, "DELETE", "/api/posts/" + published.getId(), null)).isEqualTo(204);
        assertThat(posts.findById(published.getId()).orElseThrow().getStatus()).isEqualTo(PostStatus.archived);
    }

    @Test
    void theAuthorSeesWhyAPostWasRejected() throws Exception {
        UserPrincipal writer = new UserPrincipal(UUID.randomUUID(), "AUTHOR");
        Post post = post(writer, PostStatus.pending_review);
        assertThat(call(editor, "POST", "/api/admin/posts/" + post.getId() + "/reject",
                "{\"version\": 0, \"reason\": \"Add sources\"}")).isEqualTo(204);
        assertThat(body(writer, "/api/posts/mine")).contains("\"rejectionReason\":\"Add sources\"");
        assertThat(body(writer, "/api/posts/" + post.getSlug())).contains("\"rejectionReason\":\"Add sources\"");

        assertThat(call(writer, "POST", "/api/posts/" + post.getId() + "/submit", null)).isLessThan(300);
        assertThat(body(writer, "/api/posts/mine")).doesNotContain("Add sources");
    }

    @Test
    void editorsReviewButDoNotAdministrate() throws Exception {
        String pending = "/api/admin/posts/" + post(author, PostStatus.pending_review).getId();
        for (UserPrincipal user : List.of(reader, author)) {
            assertThat(call(user, "GET", "/api/admin/posts/pending", null)).isEqualTo(403);
            assertThat(call(user, "GET", pending, null)).isEqualTo(403);
            assertThat(call(user, "POST", pending + "/approve", null)).isEqualTo(403);
        }
        String category = "{\"name\": \"C " + UUID.randomUUID() + "\"}";
        assertThat(call(editor, "POST", "/api/admin/categories", category)).isEqualTo(403);
        assertThat(call(admin, "POST", "/api/admin/categories", category)).isEqualTo(201);
        assertThat(call(editor, "GET", "/api/admin/posts/pending", null)).isEqualTo(200);
        assertThat(call(editor, "GET", pending + "/history", null)).isEqualTo(200);
        assertThat(call(editor, "POST", pending + "/approve", "{\"version\": 0}")).isEqualTo(204);
        assertThat(call(admin, "POST", "/api/admin/posts/" + post(author, PostStatus.pending_review).getId() + "/reject",
                "{\"version\": 0, \"reason\": \"typo\"}")).isEqualTo(204);
    }

    @Test
    void onlyAdministratorsReviewTheirOwnPost() throws Exception {
        Post own = post(editor, PostStatus.pending_review); // from the time they were an author
        String path = "/api/admin/posts/" + own.getId();
        assertThat(call(editor, "POST", path + "/approve", "{\"version\": 0}")).isEqualTo(403);
        assertThat(call(editor, "POST", path + "/reject", "{\"version\": 0, \"reason\": \"x\"}")).isEqualTo(403);
        assertThat(posts.findById(own.getId()).orElseThrow().getStatus()).isEqualTo(PostStatus.pending_review);

        assertThat(call(admin, "POST", "/api/admin/posts/" + post(admin, PostStatus.pending_review).getId() + "/approve",
                "{\"version\": 0}")).isEqualTo(204);
        assertThat(call(admin, "POST", "/api/admin/posts/" + post(admin, PostStatus.pending_review).getId() + "/reject",
                "{\"version\": 0, \"reason\": \"x\"}")).isEqualTo(204);
    }

    @Test
    void unpublishedPostsAreSeenByTheirAuthorAndReviewers() throws Exception {
        String draft = "/api/posts/" + post(author, PostStatus.draft).getSlug();
        String pending = "/api/posts/" + post(author, PostStatus.pending_review).getSlug();
        for (UserPrincipal user : List.of(author, admin)) {
            assertThat(call(user, "GET", draft, null)).isEqualTo(200);
            assertThat(call(user, "GET", pending, null)).isEqualTo(200);
        }
        assertThat(call(editor, "GET", draft, null)).isEqualTo(403);
        assertThat(call(editor, "GET", pending, null)).isEqualTo(200);
        assertThat(call(reader, "GET", pending, null)).isEqualTo(403);
    }
}
