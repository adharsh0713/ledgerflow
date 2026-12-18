package com.ledgerflow.web;

import com.ledgerflow.dto.AuthDtos.AuditEventView;
import com.ledgerflow.dto.AuthDtos.TenantResponse;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.service.ReportingService;
import com.ledgerflow.service.TenantAdminService;
import jakarta.validation.Valid;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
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

    public PlatformController(TenantAdminService adminService,
                              ReportingService reportingService,
                              AuthorizationService authz) {
        this.adminService = adminService;
        this.reportingService = reportingService;
        this.authz = authz;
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
        return reportingService.platformAudit(PageRequest.of(page, size));
    }
}
