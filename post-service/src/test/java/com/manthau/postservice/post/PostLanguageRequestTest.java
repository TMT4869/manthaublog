package com.manthau.postservice.post;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.manthau.postservice.post.create.CreatePostRequest;
import com.manthau.postservice.post.update.UpdatePostRequest;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PostLanguageRequestTest {
    private final ObjectMapper mapper = JsonMapper.builder().build();

    @Test
    void legacyPayloadsCanOmitLanguage() throws Exception {
        String body = """
                {"title":"Title","content":"Article","categorySlug":"engineering","tagSlugs":[]}
                """;
        assertNull(mapper.readValue(body, CreatePostRequest.class).language());
        assertNull(mapper.readValue(body, UpdatePostRequest.class).language());
    }

    @Test
    void acceptsLanguagesBeyondEnglishAndVietnamese() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertTrue(validator.validate(new CreatePostRequest("Título", "Artículo", null, null,
                    "engineering", List.of(), "es")).isEmpty());
            assertTrue(validator.validate(new UpdatePostRequest("Title", "Article", null, null,
                    "engineering", List.of(), "fil")).isEmpty());
            assertFalse(validator.validate(new UpdatePostRequest("Title", "Article", null, null,
                    "engineering", List.of(), "English")).isEmpty());
        }
    }
}
