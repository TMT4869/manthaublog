package com.manthau.postservice.admin.checks;

import com.manthau.postservice.Containers;
import com.manthau.postservice.category.domain.Category;
import com.manthau.postservice.category.domain.CategoryRepository;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.domain.PostStatus;
import com.manthau.postservice.shared.exception.NotFoundException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {"app.outbox.poll-interval-ms=3600000", "app.review.internal-hosts=manthaublog.com"})
@Import(Containers.class)
@EnabledIfDockerAvailable
class ReviewChecksIntegrationTest {

    @Autowired ReviewChecksHandler checks;
    @Autowired PostRepository posts;
    @Autowired CategoryRepository categories;

    private Post post(String content, String cover, PostStatus status) {
        String slug = "c-" + UUID.randomUUID();
        Category category = categories.findAll().stream().findFirst().orElseGet(() ->
                categories.saveAndFlush(Category.builder().name("General").slug("general").build()));
        return posts.saveAndFlush(Post.builder().authorId(UUID.randomUUID()).title(slug).slug(slug).content(content)
                .coverImageUrl(cover).language("en").category(category).status(status).readingTimeMinutes((short) 1).build());
    }

    private Map<String, ReviewCheck> run(Post p) {
        ReviewChecksDto dto = checks.handle(p.getId());
        assertThat(dto.version()).isEqualTo(p.getVersion());
        return dto.checks().stream().collect(Collectors.toMap(ReviewCheck::code, c -> c));
    }

    @Test
    void goodPostPassesEverything() {
        String body = "word ".repeat(300) + UUID.randomUUID() + " [home](https://manthaublog.com/p/x)";
        Map<String, ReviewCheck> c = run(post(body, "https://manthaublog.com/media/c.png", PostStatus.pending_review));

        assertThat(c.values()).extracting(ReviewCheck::status).containsOnly(ReviewCheck.Status.PASS);
        assertThat(c.get("min_length").message()).isEqualTo("Minimum length (300+ words)");
        assertThat(c.keySet()).containsExactlyInAnyOrder("min_length", "cover_image", "duplicate_content", "external_links");
    }

    @Test
    void shortPostWithoutCoverAndWithExternalLinksIsFlagged() {
        String body = "Too short " + UUID.randomUUID() + ". See [a](https://a.example) and [b](https://b.example).";
        Map<String, ReviewCheck> c = run(post(body, " ", PostStatus.pending_review));

        assertThat(c.get("min_length").status()).isEqualTo(ReviewCheck.Status.FAIL);
        assertThat(c.get("cover_image").status()).isEqualTo(ReviewCheck.Status.WARN);
        assertThat(c.get("external_links").status()).isEqualTo(ReviewCheck.Status.WARN);
        assertThat(c.get("external_links").message()).isEqualTo("2 links to external sites (review)");
        assertThat(c.get("external_links").details()).containsExactly("https://a.example", "https://b.example");
    }

    @Test
    void copyDifferingOnlyInCaseAndWhitespaceIsADuplicate() {
        String text = "An original story " + UUID.randomUUID() + " with   several words.";
        Post original = post(text, null, PostStatus.published);
        Post copy = post("  " + text.toUpperCase().replace(" ", "\n\n ") + "\n", null, PostStatus.pending_review);
        Post unrelated = post(text + " plus one more sentence.", null, PostStatus.pending_review);

        ReviewCheck dup = run(copy).get("duplicate_content");
        assertThat(dup.status()).isEqualTo(ReviewCheck.Status.FAIL);
        assertThat(dup.message()).isEqualTo("Same content as 1 other post");
        assertThat(dup.details()).containsExactly(original.getTitle() + " (published, /p/" + original.getSlug() + ")");
        assertThat(run(unrelated).get("duplicate_content").status()).isEqualTo(ReviewCheck.Status.PASS);
    }

    @Test
    void editedContentIsCheckedAgainstItsNewFingerprint() {
        String text = "Shared text " + UUID.randomUUID();
        post(text, null, PostStatus.published);
        Post p = post("something else " + UUID.randomUUID(), null, PostStatus.draft);
        assertThat(run(p).get("duplicate_content").status()).isEqualTo(ReviewCheck.Status.PASS);

        p.setContent(text);
        p.setContentHtml(null);
        posts.saveAndFlush(p);
        assertThat(run(posts.findById(p.getId()).orElseThrow()).get("duplicate_content").status())
                .isEqualTo(ReviewCheck.Status.FAIL);
    }

    @Test
    void unknownPostIs404() {
        assertThatThrownBy(() -> checks.handle(UUID.randomUUID())).isInstanceOf(NotFoundException.class);
    }
}
