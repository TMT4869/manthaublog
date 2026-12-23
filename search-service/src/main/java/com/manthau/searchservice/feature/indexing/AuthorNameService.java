package com.manthau.searchservice.feature.indexing;

import com.manthau.searchservice.feature.document.PostDocument;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.query.UpdateQuery;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;

/** Every indexed post carries its author's name, so that readers can search by it. */
@Service
@RequiredArgsConstructor
@Slf4j
public class AuthorNameService {

    private final ElasticsearchOperations elasticsearch;
    private final AuthorProfileClient authors;

    /**
     * Copies the author's current name to all their posts. Safe to repeat. A post that is being
     * indexed at the same moment is a version conflict: this throws and the event is retried.
     */
    public void refresh(String authorId) {
        AuthorProfileDto author = authors.fetchAuthor(authorId);
        // Update-by-query only finds what a search finds: include posts indexed a moment ago.
        elasticsearch.indexOps(PostDocument.class).refresh();

        Map<String, Object> params = new HashMap<>();
        params.put("name", author.displayName());
        params.put("tag", author.nameTag());
        UpdateQuery update = UpdateQuery.builder(NativeQuery.builder()
                        .withQuery(q -> q.term(t -> t.field("author_id").value(authorId))).build())
                .withLang("painless")
                .withScript("ctx._source.author_name = params.name; ctx._source.author_name_tag = params.tag")
                .withParams(params)
                .withAbortOnVersionConflict(true)
                .build();
        var result = elasticsearch.updateByQuery(update, elasticsearch.getIndexCoordinatesFor(PostDocument.class));
        log.info("Renamed the author of {} posts, authorId={}", result.getUpdated(), authorId);
    }
}
