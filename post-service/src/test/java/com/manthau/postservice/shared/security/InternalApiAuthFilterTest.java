package com.manthau.postservice.shared.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class InternalApiAuthFilterTest {

    private static boolean passes(String configured, String path, String sent) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setServletPath(path);
        if (sent != null) request.addHeader(InternalApiAuthFilter.HEADER, sent);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        new InternalApiAuthFilter(configured).doFilter(request, response, chain);
        boolean passed = chain.getRequest() != null;
        assertThat(response.getStatus()).isEqualTo(passed ? 200 : 401);
        return passed;
    }

    @Test
    void internalPathsNeedTheSharedToken() throws Exception {
        assertThat(passes("s3cret", "/api/internal/x", "s3cret")).isTrue();
        assertThat(passes("s3cret", "/api/internal/x", null)).isFalse();
        assertThat(passes("s3cret", "/api/internal/x", "wrong")).isFalse();
    }

    @Test
    void otherPathsAndAnUnsetTokenAreUnaffected() throws Exception {
        assertThat(passes("s3cret", "/api/public", null)).isTrue();
        assertThat(passes("", "/api/internal/x", null)).isTrue();
    }
}
