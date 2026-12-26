package com.ledgerflow.web;

import com.ledgerflow.dto.AuthDtos.AuditEventView;
import com.ledgerflow.dto.AuthDtos.TenantResponse;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.service.MfaService;
import com.ledgerflow.service.ReportingService;
import com.ledgerflow.service.TenantAdminService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Platform Console endpoints (SAAS §6.13). Platform roles are separate
 * from tenant roles: these routes expose tenant metadata, status and
 * health only — never journal lines, merchant bank details or raw
 * statement contents.
 */
@RestController
@RequestMapping("/api/v1/platform")
public class PlatformController {

    private final TenantAdminService adminService;
    private final ReportingService reportingService;
    private final AuthorizationService authz;
    private final MfaService mfaService;

    public PlatformController(TenantAdminService adminService,
                              ReportingService reportingService,
                              AuthorizationService authz,
                              MfaService mfaService) {
        this.adminService = adminService;
        this.reportingService = reportingService;
        this.authz = authz;
        this.mfaService = mfaService;
    }

    @GetMapping("/tenants")
    public List<TenantResponse> tenants() {
        return adminService.listTenantsForPlatform();
    }

    @PatchMapping("/tenants/{tenantId}/status")
    public TenantResponse setTenantStatus(@PathVariable UUID tenantId,
                                          @Valid @RequestBody Map<String, String> body) {
        return adminService.setTenantStatus(tenantId, body.get("status"));
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        authz.requireAnyPlatformRole();
        return reportingService.platformHealth();
    }

    @GetMapping("/audit")
    public PageResponse<AuditEventView> audit(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        authz.requireAnyPlatformRole();
        return reportingService.platformAudit(Pagination.of(page, size));
    }

    /**
     * Break-glass MFA reset: clears a user's MFA
     * enrolment, recovery codes and outstanding challenges, and revokes
     * all their sessions. For a user who lost both their authenticator
     * and their recovery codes. PLATFORM_ADMIN only; audited as
     * MFA_ADMIN_RESET.
     */
    @PostMapping("/users/{userId}/mfa/reset")
    public void resetUserMfa(@PathVariable UUID userId) {
        authz.requirePlatformRole("PLATFORM_ADMIN");
        mfaService.adminReset(userId);
    }
}
