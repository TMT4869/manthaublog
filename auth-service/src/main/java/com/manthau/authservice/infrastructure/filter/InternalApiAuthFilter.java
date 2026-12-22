package com.manthau.authservice.infrastructure.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Service-to-service authentication for the internal API: callers send the shared
 * {@code INTERNAL_API_TOKEN} in {@value #HEADER}. A blank token leaves the check off, so
 * services can be upgraded first and the token switched on afterwards.
 */
@Component
public class InternalApiAuthFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Internal-Token";

    private static final Logger log = LoggerFactory.getLogger(InternalApiAuthFilter.class);

    private final byte[] token;

    public InternalApiAuthFilter(@Value("${app.internal-api.token:}") String token) {
        this.token = token.trim().getBytes(StandardCharsets.UTF_8);
        if (this.token.length == 0) log.warn("INTERNAL_API_TOKEN is not set: the internal API is open to anyone who can reach this port");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // The servlet path is decoded, so "%69nternal" cannot slip past.
        String path = request.getServletPath() + (request.getPathInfo() == null ? "" : request.getPathInfo());
        return token.length == 0 || !path.startsWith("/internal/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String sent = request.getHeader(HEADER);
        if (sent != null && MessageDigest.isEqual(token, sent.getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/problem+json");
        response.getWriter().write("{\"status\":401,\"title\":\"Unauthorized\",\"detail\":\"Missing or wrong service token\"}");
    }
}
