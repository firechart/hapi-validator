package io.github.firechart.validator;

import io.opentelemetry.api.trace.Span;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/// Gives every request an identifier that ties together the client, the logs and the trace:
///  - taken from the {@code X-Request-Id} request header, or generated when there is none;
///  - returned in the {@code X-Request-Id} response header;
///  - put on the server span as {@code validator.request.id};
///  - available to the log pattern as {@code %X{request_id}}, next to {@code %X{trace_id}}.
///
/// Runs after the OpenTelemetry filter, so that the server span of the request already exists.
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 10)
public class RequestIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Request-Id";
    public static final String MDC_REQUEST_ID = "request_id";
    public static final String MDC_TRACE_ID = "trace_id";

    /// What a client may send: anything else is replaced, since the value ends up in logs and headers.
    private static final Pattern ACCEPTABLE = Pattern.compile("[A-Za-z0-9._:\\-]{1,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var requestId = request.getHeader(HEADER);
        if (requestId == null || !ACCEPTABLE.matcher(requestId).matches()) {
            requestId = UUID.randomUUID().toString();
        }
        response.setHeader(HEADER, requestId);

        var span = Span.current();
        span.setAttribute(ValidationTelemetry.REQUEST_ID, requestId);
        var spanContext = span.getSpanContext();
        // The OpenTelemetry logback integration adds trace_id too where it is active; setting it
        // here makes the log pattern work in every setup.
        boolean traceIdSet = false;
        MDC.put(MDC_REQUEST_ID, requestId);
        if (spanContext.isValid() && MDC.get(MDC_TRACE_ID) == null) {
            MDC.put(MDC_TRACE_ID, spanContext.getTraceId());
            traceIdSet = true;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_REQUEST_ID);
            if (traceIdSet) {
                MDC.remove(MDC_TRACE_ID);
            }
        }
    }
}
