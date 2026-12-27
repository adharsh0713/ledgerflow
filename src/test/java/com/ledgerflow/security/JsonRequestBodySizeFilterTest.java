package com.ledgerflow.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.unit.DataSize;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JSON body-size cap enforcement. The filter is
 * exercised directly with a 1 KB test limit (the production default
 * is 1 MB) so the oversized cases are cheap. Red-green: the
 * chunked/unknown-length test failed on the first version of the
 * filter, which checked only the declared Content-Length and passed
 * an unknown-length body straight through; the bounded read was
 * added to make it pass.
 */
class JsonRequestBodySizeFilterTest {

    private static final int LIMIT = 1024;

    private final JsonRequestBodySizeFilter filter =
        new JsonRequestBodySizeFilter(DataSize.ofBytes(LIMIT));

    private MockHttpServletRequest jsonPost(String path, byte[] body) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
        req.setContentType("application/json");
        req.setContent(body);
        return req;
    }

    private static byte[] bytes(int size) {
        byte[] b = new byte[size];
        Arrays.fill(b, (byte) 'x');
        return b;
    }

    private static byte[] readChainBody(MockFilterChain chain) throws Exception {
        return chain.getRequest().getInputStream().readAllBytes();
    }

    @Test
    void oversizedDeclaredLengthIs413() throws Exception {
        MockHttpServletRequest req = jsonPost("/api/v1/merchants", bytes(2 * LIMIT));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(413, res.getStatus());
        String body = res.getContentAsString();
        assertTrue(body.contains("\"code\":\"REQUEST_BODY_TOO_LARGE\""), body);
        assertTrue(body.contains("\"status\":413"), body);
        assertTrue(body.contains("\"error\":\"Payload Too Large\""), body);
        assertTrue(body.contains("limited to 1 KB"), body);
        assertCorrelationId(res, body);
        assertTrue(chain.getRequest() == null, "oversized body must not reach the chain");
    }

    @Test
    void chunkedUnknownLengthOverCapIs413() throws Exception {
        // Chunked: no Content-Length, so the declared-length fast path
        // cannot see the size — the bounded read must catch it.
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/merchants") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }

            @Override
            public int getContentLength() {
                return -1;
            }
        };
        req.setContentType("application/json");
        req.setContent(bytes(LIMIT + 1));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(413, res.getStatus());
        assertTrue(res.getContentAsString().contains("\"code\":\"REQUEST_BODY_TOO_LARGE\""));
        assertTrue(chain.getRequest() == null, "oversized chunked body must not reach the chain");
    }

    @Test
    void bodyExactlyAtLimitPasses() throws Exception {
        byte[] body = bytes(LIMIT);
        MockHttpServletRequest req = jsonPost("/api/v1/merchants", body);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest(), "body at exactly the limit must reach the chain");
        assertTrue(Arrays.equals(body, readChainBody(chain)),
            "downstream must read the full body unchanged");
    }

    @Test
    void normalSmallJsonBodyPassesUnchanged() throws Exception {
        byte[] body = "{\"merchantCode\":\"M1\",\"name\":\"Acme\"}".getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest req = jsonPost("/api/v1/merchants", body);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest());
        assertTrue(Arrays.equals(body, readChainBody(chain)),
            "downstream must read the exact bytes the client sent");
        assertEquals(body.length, chain.getRequest().getContentLengthLong());
    }

    @Test
    void nonJsonBodyUnaffected() throws Exception {
        // Multipart uploads have their own 20 MB cap and must pass
        // through this filter untouched, however large.
        MockHttpServletRequest req = new MockHttpServletRequest(
            "POST", "/api/v1/reconciliation/imports");
        req.setContentType("multipart/form-data; boundary=----x");
        req.setContent(bytes(2 * LIMIT));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertSame(req, chain.getRequest(), "non-JSON request must pass through unwrapped");
        assertTrue(Arrays.equals(bytes(2 * LIMIT), readChainBody(chain)));
    }

    @Test
    void getRequestsUnaffected() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(
            "GET", "/api/v1/merchants");
        req.setContentType("application/json");
        req.setContent(bytes(2 * LIMIT));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertSame(req, chain.getRequest(), "GETs are never capped");
    }

    @Test
    void nonApiPathUnaffected() throws Exception {
        MockHttpServletRequest req = jsonPost("/login.html", bytes(2 * LIMIT));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertSame(req, chain.getRequest(), "only /api/v1/** is capped");
    }

    @Test
    void plusJsonContentTypeIsCapped() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(
            "POST", "/api/v1/merchants");
        req.setContentType("application/hal+json");
        req.setContent(bytes(2 * LIMIT));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(413, res.getStatus());
        assertTrue(res.getContentAsString().contains("\"code\":\"REQUEST_BODY_TOO_LARGE\""));
    }

    /**
     * Review finding (Minor 6): an invalid JSON charset used to escape
     * as a 500 from CachedBodyRequest.getReader (Charset.forName
     * throws). The filter must fail malformed input cleanly with a
     * 400. Red-green: on the old code the request passes through
     * untouched (status 200), so the status assertion fails.
     */
    @Test
    void invalidCharsetIs400() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(
            "POST", "/api/v1/merchants");
        req.setContentType("application/json; charset=bogus");
        req.setContent(bytes(10));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(400, res.getStatus());
        String body = res.getContentAsString();
        assertTrue(body.contains("\"status\":400"), body);
        assertTrue(body.contains("Invalid character set"), body);
        assertCorrelationId(res, body);
        assertTrue(chain.getRequest() == null, "malformed input must not reach the chain");
    }

    @Test
    void validCharsetPassesAndReaderWorks() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(
            "POST", "/api/v1/merchants");
        req.setContentType("application/json; charset=UTF-8");
        req.setContent("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest(), "a valid charset must reach the chain");
        java.io.BufferedReader reader = chain.getRequest().getReader();
        StringBuilder read = new StringBuilder();
        int ch;
        while ((ch = reader.read()) != -1) read.append((char) ch);
        assertEquals("{\"a\":1}", read.toString());
    }

    /**
     * Finding: in Tomcat, getCharacterEncoding()
     * returns null for a bogus charset, so a check that reads it
     * never fires — the bogus charset still 500s live. The filter
     * must parse the charset from the raw Content-Type header
     * instead. Red-green: on the old code this passes through with
     * 200, because the null encoding skips the check.
     */
    @Test
    void invalidCharsetIs400WhenContainerReportsNoEncoding() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(
            "POST", "/api/v1/merchants") {
            @Override
            public String getCharacterEncoding() {
                return null; // what Tomcat reports for a bogus charset
            }
        };
        req.setContentType("application/json; charset=bogus");
        req.setContent(bytes(10));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(400, res.getStatus());
        String body = res.getContentAsString();
        assertTrue(body.contains("Invalid character set"), body);
        assertTrue(chain.getRequest() == null, "malformed input must not reach the chain");
    }

    private void assertCorrelationId(MockHttpServletResponse res, String body) {
        String header = res.getHeader("X-Correlation-Id");
        assertNotNull(header, "X-Correlation-Id header must be present");
        assertTrue(!header.isBlank());
        assertTrue(body.contains("\"correlationId\":\"" + header + "\""),
            "body and header correlation ids must match, got: " + body);
    }
}
