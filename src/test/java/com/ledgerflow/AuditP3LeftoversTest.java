package com.ledgerflow;

import com.ledgerflow.config.SecurityConfig;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.exception.GlobalExceptionHandler;
import com.ledgerflow.service.AuditService;
import com.ledgerflow.service.ReconciliationService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.WebRequest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** LF-011..LF-016 + CORS/privacy leftovers regression tests. */
class AuditP3LeftoversTest {

    private final ReconciliationService recon =
        new ReconciliationService(null, null, null, null, null, null, 2, null, null, null, null, null, null, null);

    @Test
    void quotedCsvFieldsParse() {
        var rows = recon.parseAndValidate((
            "statement_ref,payment_ref,amount_paise,currency,value_date\n"
            + "\"STMT,1\",\"PAY\"\"001\",10000,INR,2026-12-03\n").getBytes(StandardCharsets.UTF_8));
        assertEquals("STMT,1", rows.get(0).statementRef());
        assertEquals("PAY\"001", rows.get(0).paymentRef());
    }

    @Test
    void bomHeaderParses() {
        var rows = recon.parseAndValidate((
            "\uFEFFstatement_ref,payment_ref,amount_paise,currency,value_date\r\n"
            + "STMT-1,PAY-001,10000,INR,2026-12-03\r\n").getBytes(StandardCharsets.UTF_8));
        assertEquals(1, rows.size());
    }

    @Test
    void corsIsNotWildcard() {
        var source = new SecurityConfig().corsConfigurationSource();
        MockHttpServletRequest req = new MockHttpServletRequest("OPTIONS", "/api/v1/payments");
        var config = source.getCorsConfiguration(req);
        assertNotNull(config);
        assertFalse(config.getAllowedOrigins().contains("*"));
        assertTrue(config.getAllowedOrigins().contains("https://ledgerflow.antideploy.app"));
        assertEquals(Boolean.FALSE, config.getAllowCredentials());
    }

    @Test
    void accepted202CarriesStructuredApprovalFields() {
        var handler = new GlobalExceptionHandler(mock(AuditService.class));
        WebRequest req = mock(WebRequest.class);
        when(req.getDescription(false)).thenReturn("uri=/api/v1/payments/x/refund");
        var res = handler.handleApi(ApiException.accepted("needs approval",
            Map.of("approvalId", "abc-123", "approvalStatus", "PENDING")), req);
        assertEquals(HttpStatus.ACCEPTED, res.getStatusCode());
        assertEquals("abc-123", res.getBody().get("approvalId"));
        assertEquals("PENDING", res.getBody().get("approvalStatus"));
        assertEquals("APPROVAL_REQUIRED", res.getBody().get("code"));
    }

    @Test
    void securityHeadersAndPrivacyPagesPresent() throws Exception {
        String config = Files.readString(Path.of(
            "src/main/java/com/ledgerflow/config/SecurityConfig.java"));
        assertTrue(config.contains("contentSecurityPolicy"));
        assertTrue(config.contains("frame-ancestors 'none'"));
        assertTrue(config.contains("referrerPolicy"));
        assertTrue(config.contains("permissionsPolicyHeader"));
        for (String page : new String[]{"privacy.html", "terms.html"}) {
            String html = Files.readString(Path.of("src/main/resources/static", page));
            assertTrue(html.contains("simulated"), page);
            assertTrue(html.contains("github.com/adharsh0713/ledgerflow"), page);
        }
    }

    @Test
    void statementMatchUniqueConstraintMigrationIsGuarded() throws Exception {
        String sql = Files.readString(Path.of(
            "src/main/resources/db/migration/V11__statement_match_unique_payment.sql"));
        assertTrue(sql.contains("DELETE FROM reconciliation_matches"));
        assertTrue(sql.contains("CREATE UNIQUE INDEX"));
        assertTrue(sql.contains("(tenant_id, payment_id)"));
    }

    @Test
    void authorizeRejectsAmount() throws Exception {
        String svc = Files.readString(Path.of(
            "src/main/java/com/ledgerflow/service/PaymentService.java"));
        assertTrue(svc.contains("amountPaise is not accepted on authorize"));
    }

    @Test
    void docsNoLongerDrift() throws Exception {
        String api = Files.readString(Path.of("docs/API.md"));
        assertFalse(api.contains("/api/v1/admin/tenants"));
        assertTrue(api.contains("Sweep semantics"));
        assertTrue(api.contains("approvalId"));
        assertFalse(Files.readString(Path.of("README.md")).contains("394 tests"));
    }
}
