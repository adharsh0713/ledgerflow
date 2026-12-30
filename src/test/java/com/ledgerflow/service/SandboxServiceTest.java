package com.ledgerflow.service;

import com.ledgerflow.domain.Tenant;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.AppUserRepository;
import com.ledgerflow.repository.TenantEntitlementRepository;
import com.ledgerflow.repository.TenantMembershipRepository;
import com.ledgerflow.repository.TenantRepository;
import com.ledgerflow.security.ApiRateLimiter;
import com.ledgerflow.security.SandboxLimits;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Demo sandbox bounds (V10) without a database: the per-IP creation
 * rate limit and the tenant expiry logic. Creation/seeding/isolation
 * against real PostgreSQL is SandboxIntegrationTest.
 */
class SandboxServiceTest {

    private SandboxService service(ApiRateLimiter limiter, TenantAdminService tenantAdmin) {
        return new SandboxService(tenantAdmin, mock(MerchantService.class),
            mock(PaymentService.class), mock(SettlementService.class),
            mock(ReconciliationService.class), mock(AuthService.class),
            mock(AuditService.class), mock(SandboxCleanupWorker.class),
            mock(TenantRepository.class), mock(TenantEntitlementRepository.class),
            mock(AppUserRepository.class), mock(TenantMembershipRepository.class),
            mock(PasswordEncoder.class), limiter,
            Clock.fixed(Instant.parse("2026-12-14T00:00:00Z"), ZoneOffset.UTC));
    }

    private HttpServletRequest requestFrom(String ip) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getRemoteAddr()).thenReturn(ip);
        return req;
    }

    @Test
    void creationBeyondPerIpLimitIs429AndCreatesNothing() {
        ApiRateLimiter limiter = new ApiRateLimiter();
        TenantAdminService tenantAdmin = mock(TenantAdminService.class);
        SandboxService service = service(limiter, tenantAdmin);
        // Exhaust the bucket the way five earlier creations would.
        for (int i = 0; i < SandboxLimits.MAX_CREATIONS_PER_IP; i++) {
            assertTrue(limiter.tryAcquire("demo-sandbox:203.0.113.7",
                SandboxLimits.MAX_CREATIONS_PER_IP, SandboxLimits.CREATION_WINDOW));
        }
        ApiException ex = assertThrows(ApiException.class,
            () -> service.createSandbox(requestFrom("203.0.113.7")));
        assertEquals(429, ex.getStatus().value());
        assertEquals("RATE_LIMITED", ex.getCode());
        verifyNoInteractions(tenantAdmin);
    }

    @Test
    void sandboxExpiryLogic() {
        Instant now = Instant.parse("2026-12-14T12:00:00Z");
        Tenant sandbox = new Tenant();
        sandbox.setSandbox(true);
        sandbox.setExpiresAt(now.plusSeconds(3600));
        assertFalse(sandbox.isExpiredSandbox(now));
        // writesAllowed reads the wall clock.
        sandbox.setExpiresAt(Instant.now().plusSeconds(3600));
        assertTrue(sandbox.writesAllowed());

        sandbox.setExpiresAt(now.minusSeconds(1));
        assertTrue(sandbox.isExpiredSandbox(now));
        // writesAllowed reads the wall clock, so use a clearly past date.
        sandbox.setExpiresAt(Instant.parse("2020-01-01T00:00:00Z"));
        assertFalse(sandbox.writesAllowed(), "expired sandbox is read-only at best");

        Tenant real = new Tenant();
        real.setSandbox(false);
        real.setExpiresAt(null);
        assertFalse(real.isExpiredSandbox(now), "real tenants never expire");
        assertTrue(real.writesAllowed());
    }
}
