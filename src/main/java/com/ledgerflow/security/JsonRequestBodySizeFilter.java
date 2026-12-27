package com.ledgerflow.security;

import com.ledgerflow.exception.RequestBodyTooLargeException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * an explicit cap on API JSON request bodies.
 *
 * <p>Spring MVC has no built-in JSON body limit, and Tomcat's
 * {@code maxPostSize} does not apply to JSON, so the cap lives here:
 * a servlet filter that bounds the read of every JSON body on
 * {@code /api/v1/**} (including {@code /api/v1/auth/**}) and rejects
 * anything over the cap with 413 {@code REQUEST_BODY_TOO_LARGE}
 * before any controller, service or auth work sees the body.
 *
 * <p>Cap: 1 MB ({@code ledgerflow.http.max-json-body-size}, default
 * {@code 1MB}). Justification from the DTOs
 * ({@code dto/Dtos.java}, {@code dto/AuthDtos.java}): the largest
 * bounded string field in any JSON request DTO is
 * {@code ResolveExceptionRequest.resolutionNotes} at 2,000 chars and
 * {@code AdjustmentRequest.reason} at 1,000; every other request DTO
 * is a handful of UUIDs, short strings and numbers, well under 1 KB;
 * the only unbounded-shape field is
 * {@code InviteRequest.merchantIds}, a list of 36-char UUIDs — even
 * 100 assigned merchants is ~4 KB. No JSON endpoint accepts arrays,
 * files or free-form long text; statement import is multipart, not
 * JSON. The largest legitimate JSON body is therefore a few KB, so
 * 1 MB is ~250x headroom above it and far below anything abusive.
 *
 * <p>Enforcement, two paths: a declared {@code Content-Length} over
 * the cap is rejected without reading a byte; an unknown or chunked
 * length is bounded by reading at most cap + 1 bytes and rejecting
 * as soon as the extra byte arrives — the filter never buffers more
 * than cap + 1 bytes, so a gigabyte body cannot be staged in memory.
 * A body within the cap is re-served to the rest of the chain from
 * the cached bytes, so controllers read it exactly as before.
 *
 * <p>Scope: POST/PUT/PATCH with a JSON content type on
 * {@code /api/v1/**} only. GETs, multipart uploads (separate 20 MB
 * cap, unchanged), non-JSON bodies and the static console are
 * untouched. The filter is registered first among the application's
 * own filters, before authentication, so an abusive body fails fast
 * without auth work.
 *
 * <p>The 413 is written here directly, in the standard error shape
 * ({@code timestamp / status / error / message / code / path /
 * correlationId} plus the {@code X-Correlation-Id} header), because
 * a filter runs before the DispatcherServlet and
 * {@code @RestControllerAdvice} cannot catch what it throws — the
 * same reason {@code CsrfCheckFilter} writes its 403 directly. The
 * same code and message are also mapped in
 * {@code GlobalExceptionHandler} for any non-filter throw site.
 * The log line carries the path and sizes only, never body content.
 */
@Component
public class JsonRequestBodySizeFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JsonRequestBodySizeFilter.class);

    /** Default cap: 1 MB. See the class javadoc for the justification. */
    public static final long DEFAULT_MAX_JSON_BODY_BYTES = 1_048_576L;

    private static final Set<String> BODY_METHODS = Set.of("POST", "PUT", "PATCH");
    private static final String API_PREFIX = "/api/v1/";

    private final long maxJsonBodyBytes;

    public JsonRequestBodySizeFilter(
            @Value("${ledgerflow.http.max-json-body-size:1MB}") DataSize maxJsonBodySize) {
        this.maxJsonBodyBytes = maxJsonBodySize.toBytes();
    }

    public long getMaxJsonBodyBytes() {
        return maxJsonBodyBytes;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!isJsonBodyRequest(request)) {
            chain.doFilter(request, response);
            return;
        }
        // The charset is validated here, before the request is wrapped:
        // a bogus charset (e.g. charset=bogus) used to escape as a 500
        // from CachedBodyRequest.getReader, because Charset.forName
        // throws (review finding, Minor 6). A malformed Content-Type
        // is a client error — 400 with the standard error shape, no
        // code field, matching the GlobalExceptionHandler's 400s. The
        // bogus value is never logged.
        // The charset is parsed from the raw Content-Type header, NOT
        // from getCharacterEncoding(): in Tomcat that returns null
        // for a bogus charset, so the check never fired live (found
        // 2026-12-07 — the bogus charset still 500s on the live app
        // even though the unit test, whose mock reports the charset,
        // passed). The header is the source of truth either way.
        String charset = extractCharset(request.getContentType());
        if (charset != null) {
            try {
                java.nio.charset.Charset.forName(charset);
            } catch (IllegalArgumentException ex) {
                rejectBadCharset(response, request.getRequestURI());
                return;
            }
        }
        String path = request.getRequestURI();
        long declared = request.getContentLengthLong();
        if (declared > maxJsonBodyBytes) {
            reject(response, path, declared);
            return;
        }
        byte[] body = readUpTo(request.getInputStream(), maxJsonBodyBytes + 1);
        if (body.length > maxJsonBodyBytes) {
            reject(response, path, body.length);
            return;
        }
        chain.doFilter(new CachedBodyRequest(request, body), response);
    }

    private boolean isJsonBodyRequest(HttpServletRequest request) {
        if (!BODY_METHODS.contains(request.getMethod())) {
            return false;
        }
        String path = request.getRequestURI();
        if (path == null || !path.startsWith(API_PREFIX)) {
            return false;
        }
        String contentType = request.getContentType();
        if (contentType == null) {
            return false;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.startsWith("application/json") || lower.contains("+json");
    }

    /**
     * Reads at most {@code limit} bytes, then stops: the caller only
     * needs to know whether the body exceeded the cap, never the
     * whole body. A chunked/unknown-length body is therefore bounded
     * by cap + 1 bytes in memory, not by whatever the client sends.
     */
    private static byte[] readUpTo(ServletInputStream in, long limit) throws IOException {
        byte[] buf = new byte[8192];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        long total = 0;
        int n;
        while (total < limit && (n = in.read(buf, 0, (int) Math.min(buf.length, limit - total))) != -1) {
            out.write(buf, 0, n);
            total += n;
        }
        return out.toByteArray();
    }

    private void reject(HttpServletResponse response, String path, long sizeBytes) throws IOException {
        RequestBodyTooLargeException ex = new RequestBodyTooLargeException(maxJsonBodyBytes);
        String correlationId = UUID.randomUUID().toString();
        log.warn("JSON body too large path={} sizeBytes={} limitBytes={} correlationId={}",
            path, sizeBytes, maxJsonBodyBytes, correlationId);
        response.setStatus(413); // no SC_PAYLOAD_TOO_LARGE constant in the Servlet API
        response.setContentType("application/json");
        response.setHeader("X-Correlation-Id", correlationId);
        response.getWriter().write("{"
            + "\"timestamp\":\"" + Instant.now() + "\","
            + "\"status\":413,"
            + "\"error\":\"Payload Too Large\","
            + "\"message\":\"" + ex.getMessage() + "\","
            + "\"code\":\"" + RequestBodyTooLargeException.CODE + "\","
            + "\"path\":\"" + escapeJson(path) + "\","
            + "\"correlationId\":\"" + correlationId + "\""
            + "}");
    }

    /**
     * 400 for a malformed Content-Type charset. Same error shape as
     * {@link #reject} but no {@code code} field, matching the
     * GlobalExceptionHandler's 400s; the bogus charset is never logged.
     */
    /**
     * The charset parameter of a Content-Type header, or null when
     * there is none. Parsed from the raw header value: the container's
     * {@code getCharacterEncoding()} returns null for a bogus charset
     * (Tomcat), which would silently skip validation. Quoted values
     * are unquoted; matching is case-insensitive.
     */
    static String extractCharset(String contentType) {
        if (contentType == null) return null;
        for (String param : contentType.split(";")) {
            String p = param.trim();
            if (p.length() > 8 && p.regionMatches(true, 0, "charset=", 0, 8)) {
                String value = p.substring(8).trim();
                if (value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length() - 1);
                }
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    private void rejectBadCharset(HttpServletResponse response, String path) throws IOException {
        String correlationId = UUID.randomUUID().toString();
        response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        response.setContentType("application/json");
        response.setHeader("X-Correlation-Id", correlationId);
        response.getWriter().write("{"
            + "\"timestamp\":\"" + Instant.now() + "\","
            + "\"status\":400,"
            + "\"error\":\"Bad Request\","
            + "\"message\":\"Invalid character set in Content-Type header\","
            + "\"path\":\"" + escapeJson(path) + "\","
            + "\"correlationId\":\"" + correlationId + "\""
            + "}");
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Re-serves a body already read by the filter. Both accessors
     * serve the cached bytes (Jackson uses the stream; a controller
     * using a reader gets the same bytes), and the content length
     * reports the cached length, which equals the original body
     * length for every body that reaches the chain.
     */
    static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return in.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return in.read(b, off, len);
                }

                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(jakarta.servlet.ReadListener readListener) {
                    throw new UnsupportedOperationException("Async reads are not supported");
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            // The charset was validated upstream in doFilterInternal
            // (a bogus charset is rejected with a 400 before the
            // request is wrapped), so forName cannot throw here.
            String charset = getCharacterEncoding();
            java.nio.charset.Charset cs = charset == null
                ? StandardCharsets.UTF_8 : java.nio.charset.Charset.forName(charset);
            return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body), cs));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
