package com.manthau.postservice.admin.checks;

import com.manthau.postservice.infrastructure.markdown.MarkdownRenderer;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.shared.exception.NotFoundException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Automated checks that help an admin review a post. They inform the decision, they never block it. */
@Service
public class ReviewChecksHandler {

    static final int MAX_DUPLICATES = 5;

    private final PostRepository posts;
    private final MarkdownRenderer markdown;
    private final int minWords;
    private final Set<String> internalHosts;

    public ReviewChecksHandler(PostRepository posts, MarkdownRenderer markdown,
                               @Value("${app.review.min-words:300}") int minWords,
                               @Value("${app.review.internal-hosts:localhost}") String internalHosts) {
        this.posts = posts;
        this.markdown = markdown;
        this.minWords = minWords;
        this.internalHosts = Arrays.stream(internalHosts.split(","))
                .map(s -> s.trim().toLowerCase(Locale.ROOT)).filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    @Transactional(readOnly = true)
    public ReviewChecksDto handle(UUID postId) {
        Post post = posts.findById(postId).orElseThrow(() -> new NotFoundException("Post not found"));
        String html = post.getContentHtml() != null ? post.getContentHtml() : markdown.render(post.getContent());

        List<ReviewCheck> checks = new ArrayList<>();
        checks.add(length(html));
        checks.add(cover(post));
        checks.add(duplicates(postId));
        checks.add(links(html));
        return new ReviewChecksDto(post.getId(), post.getVersion(), checks);
    }

    private ReviewCheck length(String html) {
        int words = ContentInspector.wordCount(html);
        String rule = "Minimum length (" + minWords + "+ words)";
        return words >= minWords
                ? ReviewCheck.pass("min_length", rule)
                : new ReviewCheck("min_length", ReviewCheck.Status.FAIL,
                        "Only " + words + " words, below the minimum of " + minWords, List.of());
    }

    private static ReviewCheck cover(Post post) {
        boolean present = post.getCoverImageUrl() != null && !post.getCoverImageUrl().isBlank();
        return present
                ? ReviewCheck.pass("cover_image", "Cover image present")
                : new ReviewCheck("cover_image", ReviewCheck.Status.WARN, "No cover image", List.of());
    }

    private ReviewCheck duplicates(UUID postId) {
        List<PostRepository.DuplicatePost> copies = posts.findSameContent(postId, MAX_DUPLICATES);
        if (copies.isEmpty()) return ReviewCheck.pass("duplicate_content", "No duplicate content found");
        List<String> details = copies.stream()
                .map(d -> d.getTitle() + " (" + d.getStatus() + ", /p/" + d.getSlug() + ")").toList();
        return new ReviewCheck("duplicate_content", ReviewCheck.Status.FAIL,
                "Same content as " + copies.size() + (copies.size() == MAX_DUPLICATES ? "+" : "")
                        + " other post" + (copies.size() == 1 ? "" : "s"), details);
    }

    private ReviewCheck links(String html) {
        List<String> external = ContentInspector.externalLinks(html, internalHosts);
        if (external.isEmpty()) return ReviewCheck.pass("external_links", "No links to external sites");
        return new ReviewCheck("external_links", ReviewCheck.Status.WARN,
                external.size() + " link" + (external.size() == 1 ? "" : "s") + " to external sites (review)", external);
    }
}
