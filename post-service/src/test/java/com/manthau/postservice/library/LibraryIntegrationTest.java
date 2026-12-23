package com.manthau.postservice.library;

import com.manthau.postservice.Containers;
import com.manthau.postservice.category.domain.Category;
import com.manthau.postservice.category.domain.CategoryRepository;
import com.manthau.postservice.post.decorate.PostAuthorDto;
import com.manthau.postservice.post.decorate.PostExtrasClient;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** docs/19 step 2: each reader has their own saved posts and history, holding published posts only. */
@SpringBootTest(properties = "app.outbox.poll-interval-ms=3600000")
@Import(Containers.class)
@EnabledIfDockerAvailable
class LibraryIntegrationTest {

    private static final UUID AUTHOR = UUID.randomUUID();

    @Autowired WebApplicationContext context;
    @Autowired PostRepository posts;
    @Autowired CategoryRepository categories;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @MockitoBean PostExtrasClient extras;
    MockMvc mvc;
    Category category;

    final UUID reader = UUID.randomUUID();
    final UUID other = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        category = categories.findBySlug("library").orElseGet(() ->
                categories.saveAndFlush(Category.builder().name("Library").slug("library").build()));
        when(extras.authors(any())).thenReturn(Map.of(AUTHOR, new PostAuthorDto(AUTHOR, "jane", "Jane", null)));
    }

    private MockHttpServletResponse call(UUID user, String method, String path) throws Exception {
        return mvc.perform(request(HttpMethod.valueOf(method), path).with(authentication(
                new UsernamePasswordAuthenticationToken(new UserPrincipal(user, "READER"), null,
                        List.of(new SimpleGrantedAuthority("ROLE_READER")))))).andReturn().getResponse();
    }

    private int status(UUID user, String method, String path) throws Exception {
        return call(user, method, path).getStatus();
    }

    private JsonNode get(UUID user, String path) throws Exception {
        MockHttpServletResponse response = call(user, "GET", path);
        assertThat(response.getStatus()).isEqualTo(200);
        return json.readTree(response.getContentAsString());
    }

    private List<UUID> ids(JsonNode page) {
        List<UUID> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(UUID.fromString(item.get("post").get("id").asString())));
        return ids;
    }

    private UUID post(PostStatus status) {
        String slug = "l-" + UUID.randomUUID();
        return posts.saveAndFlush(Post.builder().authorId(AUTHOR).title(slug).slug(slug).content("text").language("en")
                .category(category).status(status).publishedAt(Instant.now()).readingTimeMinutes((short) 1).build()).getId();
    }

    private void archive(UUID post) {
        jdbc.update("UPDATE posts SET status = 'archived' WHERE id = ?", post);
    }

    @Test
    void savingTwiceKeepsOneEntryAndRemovingTwiceIsFine() throws Exception {
        UUID post = post(PostStatus.published);
        String path = "/api/me/bookmarks/" + post;
        assertThat(get(reader, path).get("saved").asBoolean()).isFalse();

        assertThat(status(reader, "PUT", path)).isEqualTo(204);
        JsonNode first = get(reader, "/api/me/bookmarks");
        assertThat(status(reader, "PUT", path)).isEqualTo(204);
        assertThat(get(reader, "/api/me/bookmarks")).as("same single entry, same time").isEqualTo(first);
        assertThat(ids(first)).containsExactly(post);
        assertThat(first.get("items").get(0).get("post").get("author").get("username").asString()).isEqualTo("jane");
        assertThat(Instant.parse(first.get("items").get(0).get("at").asString())).isBefore(Instant.now().plusSeconds(5));
        assertThat(get(reader, path).get("saved").asBoolean()).isTrue();

        assertThat(status(reader, "DELETE", path)).isEqualTo(204);
        assertThat(status(reader, "DELETE", path)).isEqualTo(204);
        assertThat(ids(get(reader, "/api/me/bookmarks"))).isEmpty();
    }

    @Test
    void readersDoNotSeeOrChangeEachOthersLibrary() throws Exception {
        UUID post = post(PostStatus.published);
        status(reader, "PUT", "/api/me/bookmarks/" + post);
        status(reader, "PUT", "/api/me/history/" + post);

        assertThat(get(other, "/api/me/bookmarks/" + post).get("saved").asBoolean()).isFalse();
        assertThat(ids(get(other, "/api/me/bookmarks"))).isEmpty();
        assertThat(ids(get(other, "/api/me/history"))).isEmpty();
        status(other, "DELETE", "/api/me/bookmarks/" + post);
        status(other, "DELETE", "/api/me/history");
        assertThat(ids(get(reader, "/api/me/bookmarks"))).containsExactly(post);
        assertThat(ids(get(reader, "/api/me/history"))).containsExactly(post);
    }

    @Test
    void readingAgainMovesThePostToTheTop() throws Exception {
        UUID a = post(PostStatus.published);
        UUID b = post(PostStatus.published);
        for (UUID post : List.of(a, b, a)) assertThat(status(reader, "PUT", "/api/me/history/" + post)).isEqualTo(204);
        assertThat(ids(get(reader, "/api/me/history"))).containsExactly(a, b);

        status(reader, "PUT", "/api/me/bookmarks/" + a);
        assertThat(status(reader, "DELETE", "/api/me/history")).isEqualTo(204);
        assertThat(ids(get(reader, "/api/me/history"))).isEmpty();
        assertThat(ids(get(reader, "/api/me/bookmarks"))).as("clearing history keeps saved posts").containsExactly(a);
    }

    @Test
    void onlyPublishedPostsAreInTheLibrary() throws Exception {
        for (PostStatus hidden : List.of(PostStatus.draft, PostStatus.pending_review, PostStatus.rejected, PostStatus.archived)) {
            UUID post = post(hidden);
            assertThat(status(reader, "PUT", "/api/me/bookmarks/" + post)).isEqualTo(404);
            assertThat(status(reader, "PUT", "/api/me/history/" + post)).isEqualTo(404);
        }
        assertThat(status(reader, "PUT", "/api/me/bookmarks/" + UUID.randomUUID())).isEqualTo(404);

        UUID kept = post(PostStatus.published);
        UUID archived = post(PostStatus.published);
        for (UUID post : List.of(kept, archived)) {
            status(reader, "PUT", "/api/me/bookmarks/" + post);
            status(reader, "PUT", "/api/me/history/" + post);
        }
        archive(archived);
        assertThat(ids(get(reader, "/api/me/bookmarks"))).containsExactly(kept);
        assertThat(ids(get(reader, "/api/me/history"))).containsExactly(kept);
    }

    @Test
    void pagesCoverEveryEntryOnceEvenWithEqualTimes() throws Exception {
        List<UUID> saved = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            saved.add(post(PostStatus.published));
            status(reader, "PUT", "/api/me/bookmarks/" + saved.get(i));
        }
        jdbc.update("UPDATE reader_bookmarks SET saved_at = '2026-01-02T03:04:05.123456Z' WHERE user_id = ? AND post_id <> ?",
                reader, saved.getFirst());
        archive(saved.get(3)); // hidden posts do not shorten a page

        List<UUID> seen = new ArrayList<>();
        String cursor = "";
        for (int size : new int[] {2, 2, 2}) {
            JsonNode page = get(reader, "/api/me/bookmarks?limit=2" + cursor);
            assertThat(ids(page)).hasSize(size);
            seen.addAll(ids(page));
            JsonNode next = page.get("nextCursor");
            cursor = next.isNull() ? null : "&cursor=" + next.asString();
        }
        assertThat(cursor).as("last page").isNull();
        saved.remove(3);
        assertThat(seen).containsExactlyInAnyOrderElementsOf(saved).startsWith(saved.getFirst());
    }

    @Test
    void refusesBadInputAndGuests() throws Exception {
        for (String cursor : List.of("x", "2026-01-02T03:04:05Z", "2026-01-02T03:04:05Z_x", "_")) {
            assertThat(status(reader, "GET", "/api/me/history?cursor=" + cursor)).as(cursor).isEqualTo(400);
        }
        assertThat(status(reader, "PUT", "/api/me/bookmarks/not-a-uuid")).isEqualTo(400);
        assertThat(mvc.perform(request(HttpMethod.GET, "/api/me/bookmarks")).andReturn().getResponse().getStatus())
                .isIn(401, 403);
    }
}
