package com.ledgerflow.service;

import com.ledgerflow.domain.FinancialAdjustment;
import com.ledgerflow.domain.RefundApproval;
import com.ledgerflow.dto.AuthDtos.AdjustmentView;
import com.ledgerflow.dto.AuthDtos.RefundApprovalView;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.FinancialAdjustmentRepository;
import com.ledgerflow.repository.MerchantRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.RefundApprovalRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextResolver;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Maker-checker for high-risk financial actions (SAAS §5.5).
 *
 * <ul>
 *   <li>High-value refunds: requested by an operator/manager, executed
 *       only after a DIFFERENT Operations Manager approves. The requester
 *       can never approve their own request; with a single Operations
 *       Manager in the tenant the request stays pending (no bypass).</li>
 *   <li>Manual financial adjustments: proposed by an Operations Manager
 *       or authorised Operations Operator, approved by a different
 *       Operations Manager, then posted as a new balanced journal entry
 *       (posted entries are never edited).</li>
 * </ul>
 */
@Service
public class AdjustmentService {

    private final RefundApprovalRepository refundApprovalRepository;
    private final FinancialAdjustmentRepository adjustmentRepository;
    private final PaymentRepository paymentRepository;
    private final PaymentService paymentService;
    private final LedgerService ledgerService;
    private final TenantContextResolver resolver;
    private final AuthorizationService authz;
    private final AuditService auditService;
    private final DeniedAttemptRecorder deniedRecorder;
    private final MerchantRepository merchantRepository;
    private final IdempotencyService idempotencyService;

    public AdjustmentService(RefundApprovalRepository refundApprovalRepository,
                             FinancialAdjustmentRepository adjustmentRepository,
                             PaymentRepository paymentRepository,
                             PaymentService paymentService,
                             LedgerService ledgerService,
                             TenantContextResolver resolver,
                             AuthorizationService authz,
                             AuditService auditService,
                             DeniedAttemptRecorder deniedRecorder,
                             MerchantRepository merchantRepository,
                             IdempotencyService idempotencyService) {
        this.refundApprovalRepository = refundApprovalRepository;
        this.adjustmentRepository = adjustmentRepository;
        this.paymentRepository = paymentRepository;
        this.paymentService = paymentService;
        this.ledgerService = ledgerService;
        this.resolver = resolver;
        this.authz = authz;
        this.auditService = auditService;
        this.deniedRecorder = deniedRecorder;
        this.merchantRepository = merchantRepository;
        this.idempotencyService = idempotencyService;
    }

    // ------------------------------------------------------- refund approvals
    @Transactional(readOnly = true)
    public List<RefundApprovalView> listRefundApprovals(UUID tenantId, String status) {
        authz.requirePermission(tenantId, Permissions.REFUNDS_APPROVE);
        List<RefundApproval> list = status == null
            ? refundApprovalRepository.findByTenantId(tenantId)
            : refundApprovalRepository.findByTenantIdAndStatus(tenantId, status);
        return list.stream().map(a -> new RefundApprovalView(a.getId(), a.getPaymentId(),
            a.getMerchantId(), a.getAmountPaise(), a.getRequestedByEmail(),
            a.getStatus(), a.getCreatedAt())).toList();
    }

    @Transactional
    public PaymentResponse approveRefund(UUID tenantId, UUID approvalId, String reason) {
        authz.requirePermission(tenantId, Permissions.REFUNDS_APPROVE);
        RefundApproval approval = refundApprovalRepository
            .findByTenantIdAndId(tenantId, approvalId)
            .orElseThrow(() -> ApiException.notFound("Refund approval"));
        if (!"PENDING".equals(approval.getStatus())) {
            throw ApiException.conflict("Refund approval is already " + approval.getStatus());
        }
        var principal = TenantContextResolver.currentPrincipal();
        if (principal != null && principal.getUserId() != null
                && principal.getUserId().equals(approval.getRequestedBy())) {
            recordDenied("REFUND_APPROVED", "RefundApproval", approvalId.toString(),
                "A user cannot approve their own refund request", tenantId);
            throw ApiException.forbidden("You cannot approve your own refund request");
        }
        approval.setStatus("APPROVED");
        approval.setApproverId(principal == null ? null : principal.getUserId());
        approval.setDecidedAt(Instant.now());
        approval.setReason(reason);
        refundApprovalRepository.save(approval);
        auditService.logRich("REFUND_APPROVED", "RefundApproval", approvalId.toString(),
            "High-value refund approved for payment " + approval.getPaymentId(),
            tenantId, "SUCCESS", null, null);
        PaymentResponse response = paymentService.executeRefund(
            approval.getPaymentId(), approval.getAmountPaise(), null, false).body();
        // Complete the ORIGINAL client's idempotency key (recorded on the
        // approval when it was requested): a later retry of the original
        // refund request replays this executed refund instead of failing.
        // The key's claim was released when the 202 rolled back, so this
        // stores the result directly in this transaction.
        var hashes = idempotencyService.refundHashes(
            approval.getPaymentId(), approval.getAmountPaise(), false);
        idempotencyService.complete(approval.getIdempotencyKey(),
            approval.getPaymentId().toString(), "REFUND",
            hashes.canonical(), hashes.legacy(), response,
            org.springframework.http.HttpStatus.OK.value());
        approval.setStatus("EXECUTED");
        refundApprovalRepository.save(approval);
        return response;
    }

    @Transactional
    public RefundApprovalView rejectRefund(UUID tenantId, UUID approvalId, String reason) {
        authz.requirePermission(tenantId, Permissions.REFUNDS_APPROVE);
        RefundApproval approval = refundApprovalRepository
            .findByTenantIdAndId(tenantId, approvalId)
            .orElseThrow(() -> ApiException.notFound("Refund approval"));
        if (!"PENDING".equals(approval.getStatus())) {
            throw ApiException.conflict("Refund approval is already " + approval.getStatus());
        }
        var principal = TenantContextResolver.currentPrincipal();
        if (principal != null && principal.getUserId() != null
                && principal.getUserId().equals(approval.getRequestedBy())) {
            recordDenied("REFUND_REJECTED", "RefundApproval", approvalId.toString(),
                "A user cannot reject their own refund request", tenantId);
            throw ApiException.forbidden("You cannot reject your own refund request");
        }
        approval.setStatus("REJECTED");
        approval.setApproverId(principal == null ? null : principal.getUserId());
        approval.setDecidedAt(Instant.now());
        approval.setReason(reason);
        approval = refundApprovalRepository.save(approval);
        auditService.logRich("REFUND_REJECTED", "RefundApproval", approvalId.toString(),
            "High-value refund rejected: " + reason, tenantId, "SUCCESS", null, null);
        return new RefundApprovalView(approval.getId(), approval.getPaymentId(),
            approval.getMerchantId(), approval.getAmountPaise(),
            approval.getRequestedByEmail(), approval.getStatus(), approval.getCreatedAt());
    }

    // ------------------------------------------------- financial adjustments
    @Transactional
    public AdjustmentView proposeAdjustment(UUID tenantId, UUID merchantId, long amountPaise,
                                            String direction, String reason) {
        authz.requireWrite(tenantId, Permissions.ADJUSTMENTS_PROPOSE);
        if (amountPaise <= 0) throw ApiException.badRequest("Adjustment amount must be positive");
        if (!"CREDIT_MERCHANT".equals(direction) && !"DEBIT_MERCHANT".equals(direction)) {
            throw ApiException.badRequest("direction must be CREDIT_MERCHANT or DEBIT_MERCHANT");
        }
        // LF-010: an unknown (or foreign-tenant) merchantId used to
        // reach the FK at flush and surface as a 500. Tenant-scoped
        // lookup makes it a clean 404, indistinguishable from missing.
        merchantRepository.findByTenantIdAndId(tenantId, merchantId)
            .orElseThrow(() -> ApiException.notFound("Merchant"));
        var principal = TenantContextResolver.currentPrincipal();
        FinancialAdjustment adjustment = new FinancialAdjustment();
        adjustment.setTenantId(tenantId);
        adjustment.setMerchantId(merchantId);
        adjustment.setAmountPaise(amountPaise);
        adjustment.setDirection(direction);
        adjustment.setReason(reason);
        adjustment.setProposedBy(principal == null ? new UUID(0L, 0L) : principal.getUserId());
        adjustment.setProposedByEmail(principal == null ? "system" : principal.getUsername());
        adjustment = adjustmentRepository.save(adjustment);
        auditService.logRich("ADJUSTMENT_PROPOSED", "FinancialAdjustment",
            adjustment.getId().toString(),
            "Adjustment proposed: " + direction + " " + amountPaise + " paise",
            tenantId, "SUCCESS", null, null);
        return toView(adjustment);
    }

    @Transactional(readOnly = true)
    public List<AdjustmentView> listAdjustments(UUID tenantId, String status) {
        authz.requirePermission(tenantId, Permissions.ADJUSTMENTS_PROPOSE);
        List<FinancialAdjustment> list = status == null
            ? adjustmentRepository.findByTenantId(tenantId)
            : adjustmentRepository.findByTenantIdAndStatus(tenantId, status);
        return list.stream().map(this::toView).toList();
    }

    @Transactional
    public AdjustmentView approveAdjustment(UUID tenantId, UUID adjustmentId, String reason) {
        authz.requirePermission(tenantId, Permissions.ADJUSTMENTS_APPROVE);
        FinancialAdjustment adjustment = adjustmentRepository
            .findByTenantIdAndId(tenantId, adjustmentId)
            .orElseThrow(() -> ApiException.notFound("Adjustment"));
        if (!"PENDING".equals(adjustment.getStatus())) {
            throw ApiException.conflict("Adjustment is already " + adjustment.getStatus());
        }
        var principal = TenantContextResolver.currentPrincipal();
        if (principal != null && principal.getUserId() != null
                && principal.getUserId().equals(adjustment.getProposedBy())) {
            recordDenied("ADJUSTMENT_APPROVED", "FinancialAdjustment",
                adjustmentId.toString(), "A user cannot approve their own adjustment",
                tenantId);
            throw ApiException.forbidden("You cannot approve your own adjustment");
        }
        adjustment.setStatus("APPROVED");
        adjustment.setApproverId(principal == null ? null : principal.getUserId());
        adjustment.setDecidedAt(Instant.now());
        adjustment = adjustmentRepository.save(adjustment);
        auditService.logRich("ADJUSTMENT_APPROVED", "FinancialAdjustment",
            adjustmentId.toString(), "Adjustment approved: " + reason,
            tenantId, "SUCCESS", null, null);
        // Post immediately on approval: a new balanced entry, never an edit.
        var entry = ledgerService.postAdjustment(adjustment);
        adjustment.setStatus("POSTED");
        adjustment.setJournalEntryId(entry.getId());
        adjustment = adjustmentRepository.save(adjustment);
        auditService.logRich("ADJUSTMENT_POSTED", "FinancialAdjustment",
            adjustmentId.toString(),
            "Adjustment posted as journal " + entry.getEntryRef(),
            tenantId, "SUCCESS", null, null);
        return toView(adjustment);
    }

    @Transactional
    public AdjustmentView rejectAdjustment(UUID tenantId, UUID adjustmentId, String reason) {
        authz.requirePermission(tenantId, Permissions.ADJUSTMENTS_APPROVE);
        FinancialAdjustment adjustment = adjustmentRepository
            .findByTenantIdAndId(tenantId, adjustmentId)
            .orElseThrow(() -> ApiException.notFound("Adjustment"));
        if (!"PENDING".equals(adjustment.getStatus())) {
            throw ApiException.conflict("Adjustment is already " + adjustment.getStatus());
        }
        var principal = TenantContextResolver.currentPrincipal();
        if (principal != null && principal.getUserId() != null
                && principal.getUserId().equals(adjustment.getProposedBy())) {
            recordDenied("ADJUSTMENT_REJECTED", "FinancialAdjustment",
                adjustmentId.toString(), "A user cannot reject their own adjustment",
                tenantId);
            throw ApiException.forbidden("You cannot reject your own adjustment");
        }
        adjustment.setStatus("REJECTED");
        adjustment.setApproverId(principal == null ? null : principal.getUserId());
        adjustment.setDecidedAt(Instant.now());
        adjustment = adjustmentRepository.save(adjustment);
        auditService.logRich("ADJUSTMENT_REJECTED", "FinancialAdjustment",
            adjustmentId.toString(), "Adjustment rejected: " + reason,
            tenantId, "SUCCESS", null, null);
        return toView(adjustment);
    }

    /**
     * LF-004: DENIED rows must survive the rollback that follows the
     * forbidden throw, so they are written by DeniedAttemptRecorder in
     * a REQUIRES_NEW transaction. Auditing a denial must never break
     * the denial itself, hence the catch.
     */
    private void recordDenied(String action, String entityType, String entityId,
                              String reason, UUID tenantId) {
        try {
            deniedRecorder.recordDenied(action, entityType, entityId, reason, tenantId);
        } catch (RuntimeException ignored) {
            // The 403 still stands even if the audit write fails.
        }
    }

    private AdjustmentView toView(FinancialAdjustment a) {
        return new AdjustmentView(a.getId(), a.getMerchantId(), a.getAmountPaise(),
            a.getDirection(), a.getReason(), a.getProposedByEmail(), a.getStatus(),
            a.getJournalEntryId(), a.getCreatedAt());
    }
}
