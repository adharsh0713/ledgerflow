package com.ledgerflow.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Auth, identity and workspace-administration DTOs (SAAS §11). */
public final class AuthDtos {

    private AuthDtos() {}

    public record LoginRequest(
        @NotBlank String emailOrUsername,
        @NotBlank String password) {}

    public record WorkspaceView(UUID tenantId, String slug, String tenantName,
                                String role, String status,
                                List<UUID> assignedMerchantIds) {}

    public record MeResponse(UUID userId, String username, String email, String displayName,
                             List<String> platformRoles, List<WorkspaceView> memberships,
                             List<String> permissions, UUID currentTenantId) {}

    public record LoginResponse(MeResponse me, String csrfToken, UUID currentTenantId) {}

    public record ForgotPasswordRequest(@NotBlank @Email String email) {}

    public record ResetPasswordRequest(@NotBlank String token,
                                       @NotBlank @Size(min = 8, max = 128) String newPassword) {}

    public record SwitchWorkspaceRequest(@NotBlank UUID tenantId) {}

    public record SessionView(UUID id, Instant createdAt, Instant expiresAt,
                              Instant lastSeenAt, boolean current, String userAgent) {}

    public record CreateTenantRequest(
        @NotBlank @Size(max = 64) String slug,
        @NotBlank @Size(max = 200) String name,
        String timezone, String contactEmail) {}

    public record TenantResponse(UUID id, String slug, String name, String status,
                                 String timezone, String contactEmail,
                                 long refundApprovalThresholdPaise, Instant createdAt) {}

    public record UpdateTenantRequest(String name, String timezone, String contactEmail,
                                      Long refundApprovalThresholdPaise, String status) {}

    public record MemberView(UUID membershipId, UUID userId, String username, String email,
                             String displayName, String role, String status,
                             List<UUID> assignedMerchantIds, Instant createdAt) {}

    public record InviteRequest(@NotBlank @Email String email,
                                @NotBlank String role,
                                List<UUID> merchantIds) {}

    public record InvitationView(UUID id, String email, String role, String status,
                                 Instant expiresAt, Instant createdAt) {}

    /** Returned once at creation in dev/demo flows; never persisted or logged. */
    public record InvitationCreated(InvitationView invitation, String acceptUrl) {}

    public record AcceptInvitationRequest(@NotBlank @Size(min = 8, max = 128) String password,
                                          String displayName) {}

    public record UpdateMemberRequest(String role, String status) {}

    public record AssignMerchantRequest(@NotBlank UUID membershipId) {}

    public record ApiCredentialRequest(@NotBlank UUID merchantId,
                                       @NotBlank @Size(max = 200) String name,
                                       String scopes) {}

    public record ApiCredentialView(UUID id, String publicId, String name, String scopes,
                                    String status, Instant lastUsedAt, Instant createdAt) {}

    /** Secret shown exactly once, at creation. Never stored, never logged. */
    public record ApiCredentialCreated(ApiCredentialView credential, String secret) {}

    public record PlanView(String planCode, Integer maxMerchants, Integer maxUsers,
                           Integer maxImportRows, Integer monthlyTransactionLimit,
                           long merchantCount, long userCount) {}

    public record AuditEventView(UUID id, UUID tenantId, String actor, UUID actorUserId,
                                 String actorType, String action, String entityType,
                                 String entityId, String outcome, String reasonCode,
                                 String details, Instant createdAt) {}

    public record ReportSummaryView(UUID tenantId, long capturedGrossPaise, long feePaise,
                                    long merchantPayablePaise, long openExceptions,
                                    long paymentsCount, long merchantsCount,
                                    long settlementsCompletedPaise, String currency,
                                    Instant generatedAt) {}

    public record RefundApprovalView(UUID id, UUID paymentId, UUID merchantId, long amountPaise,
                                     String requestedByEmail, String status, Instant createdAt) {}

    public record AdjustmentRequest(@NotBlank UUID merchantId, long amountPaise,
                                    @NotBlank String direction,
                                    @NotBlank @Size(max = 1000) String reason) {}

    public record AdjustmentView(UUID id, UUID merchantId, long amountPaise, String direction,
                                 String reason, String proposedByEmail, String status,
                                 UUID journalEntryId, Instant createdAt) {}

    public record DecideRequest(@NotBlank String reason) {}
}
