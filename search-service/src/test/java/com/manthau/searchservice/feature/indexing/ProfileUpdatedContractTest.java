package com.manthau.searchservice.feature.indexing;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** contracts/events/user.profile.updated.json is what user-service sends. */
class ProfileUpdatedContractTest {

    @Test
    @SuppressWarnings("unchecked")
    void theAuthorInTheEventIsRefreshed() throws Exception {
        Path sample = Path.of("..", "contracts", "events", "user.profile.updated.json");
        assumeTrue(Files.exists(sample), "repository root not available");
        AuthorNameService names = mock(AuthorNameService.class);
        new PostEventConsumer(mock(PostIndexService.class), names)
                .onProfileUpdated(new ObjectMapper().readValue(Files.readString(sample), Map.class));
        verify(names).refresh("7c9e6679-7425-40de-944b-e07fc1f90ae7");
    }
}
