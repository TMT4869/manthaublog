package com.manthau.postservice.post.get;

import com.manthau.postservice.category.domain.Category;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.post.domain.PostRepository;
import com.manthau.postservice.post.domain.PostStatus;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GetPostHandlerTest {

    private final PostRepository posts = mock(PostRepository.class);
    private final ViewTracker tracker = mock(ViewTracker.class);
    private final GetPostHandler handler = new GetPostHandler(posts, tracker);

    @Test
    void onlyARealReadIsAView() {
        Post post = Post.builder().id(UUID.randomUUID()).authorId(UUID.randomUUID()).version(1L).title("T").slug("t")
                .content("text").language("en").status(PostStatus.published)
                .category(Category.builder().name("News").slug("news").build()).build();
        when(posts.findBySlug("t")).thenReturn(Optional.of(post));

        MockHttpServletRequest prefetch = new MockHttpServletRequest();
        prefetch.addHeader("Purpose", "prefetch");
        assertThat(handler.handle("t", prefetch).title()).isEqualTo("T");
        verifyNoInteractions(tracker);

        handler.handle("t", new MockHttpServletRequest());
        verify(tracker).trackAsync(eq(post.getId()), eq(post.getAuthorId()), isNull(), anyString(), isNull());
    }
}
