package com.ledgerflow.web;

import com.ledgerflow.dto.AuthDtos.ApiCredentialCreated;
import com.ledgerflow.dto.AuthDtos.ApiCredentialRequest;
import com.ledgerflow.dto.AuthDtos.ApiCredentialView;
import com.ledgerflow.dto.AuthDtos.AssignMerchantRequest;
import com.ledgerflow.dto.AuthDtos.CreateTenantRequest;
import com.ledgerflow.dto.AuthDtos.InvitationCreated;
import com.ledgerflow.dto.AuthDtos.InvitationView;
import com.ledgerflow.dto.AuthDtos.InviteRequest;
import com.ledgerflow.dto.AuthDtos.MemberView;
import com.ledgerflow.dto.AuthDtos.PlanView;
import com.ledgerflow.dto.AuthDtos.TenantResponse;
import com.ledgerflow.dto.AuthDtos.UpdateMemberRequest;
import com.ledgerflow.dto.AuthDtos.UpdateTenantRequest;
import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.MerchantResponse;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.security.ApiRateLimiter;
import com.ledgerflow.security.TenantContextResolver;
import com.ledgerflow.service.AuditService;
import com.ledgerflow.service.MerchantService;
import com.ledgerflow.service.ReportingService;
import com.ledgerflow.service.TenantAdminService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Workspace administration endpoints (SaaS-5, SAAS §11). All tenant-scoped
 * routes resolve the tenant from the path and validate the membership in
 * the service layer; the path value is a selector, never proof of access.
 */
@RestController
@RequestMapping("/api/v1")
public class AdminController {

    private final TenantAdminService adminService;
    private final MerchantService merchantService;
    private final ReportingService reportingService;
    private final TenantContextResolver resolver;
    private final ApiRateLimiter rateLimiter;

    public AdminController(TenantAdminService adminService, MerchantService merchantService,
                           ReportingService reportingService, TenantContextResolver resolver,
                           ApiRateLimiter rateLimiter) {
        this.adminService = adminService;
        this.merchantService = merchantService;
        this.reportingService = reportingService;
        this.resolver = resolver;
        this.rateLimiter = rateLimiter;
    }

    // ------------------------------------------------------------- tenants
    @PostMapping("/tenants")
    public ResponseEntity<TenantResponse> createTenant(@Valid @RequestBody CreateTenantRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(adminService.createTenant(
            req.slug(), req.name(), req.timezone(), req.contactEmail()));
    }

    @GetMapping("/tenants/{tenantId}")
    public TenantResponse getTenant(@PathVariable UUID tenantId) {
        return adminService.getTenant(tenantId);
    }

    @PatchMapping("/tenants/{tenantId}")
    public TenantResponse updateTenant(@PathVariable UUID tenantId,
                                       @Valid @RequestBody UpdateTenantRequest req) {
        return adminService.updateTenant(tenantId, req.name(), req.timezone(),
            req.contactEmail(), req.refundApprovalThresholdPaise(), req.status());
    }

    // ------------------------------------------------------------- members
    @GetMapping("/tenants/{tenantId}/members")
    public List<MemberView> listMembers(@PathVariable UUID tenantId) {
        return adminService.listMembers(tenantId);
    }

    @PostMapping("/tenants/{tenantId}/invitations")
    public ResponseEntity<InvitationCreated> invite(@PathVariable UUID tenantId,
                                                    @Valid @RequestBody InviteRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(adminService.invite(
            tenantId, req.email(), req.role(), req.merchantIds()));
    }

    @GetMapping("/tenants/{tenantId}/invitations")
    public List<InvitationView> listInvitations(@PathVariable UUID tenantId) {
        return adminService.listInvitations(tenantId);
    }

    @PostMapping("/tenants/{tenantId}/invitations/{invitationId}/resend")
    public InvitationCreated resendInvitation(@PathVariable UUID tenantId,
                                              @PathVariable UUID invitationId) {
        return adminService.resendInvitation(tenantId, invitationId);
    }

    @PostMapping("/invitations/{token}/accept")
    public MemberView acceptInvitation(@PathVariable String token,
                                       @Valid @RequestBody com.ledgerflow.dto.AuthDtos.AcceptInvitationRequest req) {
        return adminService.acceptInvitation(token, req.password(), req.displayName());
    }

    @PatchMapping("/tenants/{tenantId}/members/{membershipId}")
    public MemberView updateMember(@PathVariable UUID tenantId,
                                   @PathVariable UUID membershipId,
                                   @Valid @RequestBody UpdateMemberRequest req) {
        return adminService.updateMember(tenantId, membershipId, req.role(), req.status());
    }

    @DeleteMapping("/tenants/{tenantId}/members/{membershipId}")
    public ResponseEntity<Void> revokeMember(@PathVariable UUID tenantId,
                                             @PathVariable UUID membershipId) {
        adminService.revokeMember(tenantId, membershipId);
        return ResponseEntity.ok().build();
    }

    // ------------------------------------------------------- merchant access
    @PostMapping("/tenants/{tenantId}/merchants/{merchantId}/users")
    public ResponseEntity<Void> assignMerchantUser(@PathVariable UUID tenantId,
                                                   @PathVariable UUID merchantId,
                                                   @Valid @RequestBody AssignMerchantRequest req) {
        adminService.assignMerchantUser(tenantId, merchantId, req.membershipId());
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/tenants/{tenantId}/merchants/{merchantId}/users/{membershipId}")
    public ResponseEntity<Void> revokeMerchantUser(@PathVariable UUID tenantId,
                                                   @PathVariable UUID merchantId,
                                                   @PathVariable UUID membershipId) {
        adminService.revokeMerchantUser(tenantId, merchantId, membershipId);
        return ResponseEntity.ok().build();
    }

    // ------------------------------------------- tenant-scoped merchant routes
    @GetMapping("/tenants/{tenantId}/merchants")
    public PageResponse<MerchantResponse> listMerchants(@PathVariable UUID tenantId,
                                                        @RequestParam(defaultValue = "0") int page,
                                                        @RequestParam(defaultValue = "20") int size) {
        resolver.useTenant(tenantId);
        return merchantService.list(Pagination.of(page, size));
    }

    @PostMapping("/tenants/{tenantId}/merchants")
    public ResponseEntity<MerchantResponse> createMerchant(@PathVariable UUID tenantId,
                                                          @Valid @RequestBody CreateMerchantRequest req) {
        resolver.useTenant(tenantId);
        return ResponseEntity.status(HttpStatus.CREATED).body(merchantService.create(req));
    }

    @GetMapping("/tenants/{tenantId}/merchants/{merchantId}")
    public MerchantResponse getMerchant(@PathVariable UUID tenantId,
                                        @PathVariable UUID merchantId) {
        resolver.useTenant(tenantId);
        return merchantService.get(merchantId);
    }

    // ------------------------------------------------------------- plan
    @GetMapping("/tenants/{tenantId}/plan")
    public PlanView plan(@PathVariable UUID tenantId) {
        return adminService.plan(tenantId);
    }

    // ------------------------------------------------------- API credentials
    @PostMapping("/tenants/{tenantId}/api-credentials")
    public ResponseEntity<ApiCredentialCreated> createApiCredential(
            @PathVariable UUID tenantId, @Valid @RequestBody ApiCredentialRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(adminService.createApiCredential(
            tenantId, req.merchantId(), req.name(), req.scopes()));
    }

    @GetMapping("/tenants/{tenantId}/api-credentials")
    public List<ApiCredentialView> listApiCredentials(@PathVariable UUID tenantId) {
        return adminService.listApiCredentials(tenantId);
    }

    @DeleteMapping("/tenants/{tenantId}/api-credentials/{id}")
    public ResponseEntity<Void> revokeApiCredential(@PathVariable UUID tenantId,
                                                    @PathVariable UUID id) {
        adminService.revokeApiCredential(tenantId, id);
        return ResponseEntity.ok().build();
    }

    // ------------------------------------------------------- audit + reports
    @GetMapping("/tenants/{tenantId}/audit-events")
    public PageResponse<com.ledgerflow.dto.AuthDtos.AuditEventView> auditEvents(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) String action,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        rateLimiter.checkList(AuditService.currentActor(), "audit-events");
        resolver.useTenant(tenantId);
        return reportingService.auditEvents(tenantId, action, Pagination.of(page, size));
    }

    /**
     * Audit-log CSV export (Phase 5): the AUDIT_EXPORT permission
     * finally has an endpoint. Tenant-scoped, read-only, capped at
     * 1,000 rows, every cell formula-sanitised (CsvSanitizer).
     */
    @GetMapping("/tenants/{tenantId}/audit-events.csv")
    public ResponseEntity<String> exportAuditEventsCsv(
            @PathVariable UUID tenantId,
            @RequestParam(required = false) String action) {
        rateLimiter.checkList(AuditService.currentActor(), "audit-events-export");
        resolver.useTenant(tenantId);
        String csv = reportingService.exportAuditCsv(tenantId, action);
        return ResponseEntity.ok()
            .header(org.springframework.http.HttpHeaders.CONTENT_TYPE, "text/csv; charset=UTF-8")
            .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"audit-events.csv\"")
            .body(csv);
    }

    @GetMapping("/tenants/{tenantId}/reports/summary")
    public com.ledgerflow.dto.AuthDtos.ReportSummaryView reportSummary(@PathVariable UUID tenantId) {
        resolver.useTenant(tenantId);
        return reportingService.reportSummary(tenantId);
    }
}
