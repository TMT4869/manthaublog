package com.manthau.authservice.infrastructure.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Puts the gateway's X-Trace-ID and X-Request-ID into the logging context. Events written during the request carry
 * the same traceId, so one request can be followed from the gateway to every consumer.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceFilter extends OncePerRequestFilter {

    public static final String TRACE_ID = "traceId";
    public static final String REQUEST_ID = "requestId";
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String traceId = validOr(request.getHeader("X-Trace-ID"), UUID.randomUUID().toString());
        String requestId = validOr(request.getHeader("X-Request-ID"), traceId);
        try (MDC.MDCCloseable _ = MDC.putCloseable(TRACE_ID, traceId);
             MDC.MDCCloseable _ = MDC.putCloseable(REQUEST_ID, requestId)) {
            chain.doFilter(request, response);
        }
    }

    private static String validOr(String header, String fallback) {
        return header != null && VALID.matcher(header).matches() ? header : fallback;
    }
}
