package com.manthau.searchservice.feature.indexing;

import com.manthau.searchservice.feature.document.PostDocument;
import com.manthau.searchservice.feature.document.PostDocumentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class PostIndexService {

    private final PostDocumentRepository repository;
    private final PostIndexClient indexClient;
    private final AuthorProfileClient authorProfileClient;

    /** Brings the index in line with post-service: indexed iff currently published. Idempotent. */
    public void reconcile(UUID postId) {
        indexClient.fetchPublishedPost(postId).ifPresentOrElse(
                this::index,
                () -> unindexPost(postId.toString()));
    }

    private void index(InternalPostDto dto) {
        AuthorProfileDto author = fetchAuthorProfile(dto);
        repository.save(PostDocument.from(dto, author)); // save by id = upsert
        log.info("Indexed post {}", dto.id());
    }

    public void unindexPost(String postId) {
        if (repository.existsById(postId)) {
            repository.deleteById(postId);
            log.info("Unindexed post {}", postId);
        }
    }

    private AuthorProfileDto fetchAuthorProfile(InternalPostDto dto) {
        if (dto.authorId() == null || dto.authorId().isBlank()) {
            return null;
        }

        try {
            return authorProfileClient.fetchAuthor(dto.authorId());
        } catch (Exception ex) {
            log.warn("Unable to enrich author profile for postId={}, authorId={}", dto.id(), dto.authorId(), ex);
            return null;
        }
    }
}
