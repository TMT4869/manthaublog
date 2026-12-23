package com.manthau.postservice.post.get;

import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.domain.PostStatus;
import com.manthau.postservice.shared.exception.ForbiddenException;
import com.manthau.postservice.shared.exception.NotFoundException;
import com.manthau.postservice.shared.security.UserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

@Service
@RequiredArgsConstructor
public class GetPostHandler {

    private final PostRepository postRepository;
    private final ViewTracker viewTracker;

    @Transactional(readOnly = true)
    public PostDetailDto handle(String slug, HttpServletRequest request) {
        Post post = postRepository.findBySlug(slug)
                .orElseThrow(() -> new NotFoundException("Post not found"));

        // Access control stays on the main read path.
        UserPrincipal user = UserPrincipal.current();
        if (post.getStatus() != PostStatus.published && !mayPreview(user, post)) {
            throw new ForbiddenException("Access denied");
        }

        PostDetailDto dto = PostDetailDto.from(post);

        // Tracking is fire-and-forget: Redis/RabbitMQ problems never delay or fail the read.
        // The frontend marks requests made before anybody opens the page, such as for link previews.
        if (post.getStatus() == PostStatus.published && !"prefetch".equals(request.getHeader("Purpose"))) {
            viewTracker.trackAsync(
                    post.getId(),
                    post.getAuthorId(),
                    user != null ? user.userId() : null,
                    user == null ? ipHash(request) : null,
                    request.getHeader("Referer"));
        }
        return dto;
    }

    private static boolean mayPreview(UserPrincipal user, Post post) {
        return user != null && (post.getAuthorId().equals(user.userId()) || user.isAdmin()
                || (user.canReview() && post.getStatus() == PostStatus.pending_review));
    }

    static String ipHash(HttpServletRequest request) {
        try {
            // The gateway sets X-Real-IP; the remote address is the gateway itself.
            String realIp = request.getHeader("X-Real-IP");
            String ip = realIp != null ? realIp : request.getRemoteAddr();
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(ip.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (Exception e) {
            return "unknown";
        }
    }
}
