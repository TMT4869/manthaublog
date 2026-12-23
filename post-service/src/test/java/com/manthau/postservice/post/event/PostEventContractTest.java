package com.manthau.postservice.post.event;

import com.manthau.postservice.EventContract;
import com.manthau.postservice.post.domain.Post;
import com.manthau.postservice.shared.outbox.OutboxEvent;
import com.manthau.postservice.shared.outbox.OutboxEventRepository;
import com.manthau.postservice.shared.outbox.OutboxWriter;
import com.manthau.postservice.shared.web.TraceFilter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PostEventContractTest {

    private final OutboxEventRepository repository = mock(OutboxEventRepository.class);
    private final PostEventOutbox events = new PostEventOutbox(new OutboxWriter(repository, new ObjectMapper()));

    @Test
    void producedEventsMatchTheContract() {
        Post post = Post.builder().id(UUID.randomUUID()).authorId(UUID.randomUUID()).version(2L)
                .title("T").slug("t").language("en").build();
        try (var _ = MDC.putCloseable(TraceFilter.TRACE_ID, "trace-1")) {
            events.submitted(post);
            events.approved(post);
            events.rejected(post, "why");
            events.archived(post);
        }
        ArgumentCaptor<OutboxEvent> saved = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(repository, times(4)).save(saved.capture());
        assertThat(saved.getAllValues()).extracting(OutboxEvent::getEventType)
                .containsExactly("post.submitted", "post.approved", "post.rejected", "post.archived");
        saved.getAllValues().forEach(e -> EventContract.assertMatches(e.getEventType(), e.getPayload()));
    }

    @Test
    void viewEventsMatchTheContract() {
        ObjectMapper mapper = new ObjectMapper();
        EventContract.assertMatches("post.view.tracked", mapper.writeValueAsString(
                new PostViewEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null, "hash",
                        "https://example.com", Instant.now())));
        ViewCountUpdatedEvent total = mapper.readValue(
                EventContract.sample("view.count.updated"), ViewCountUpdatedEvent.class);
        assertThat(total.viewCount()).isEqualTo(42);
        assertThat(total.postId()).isNotNull();
    }
}
