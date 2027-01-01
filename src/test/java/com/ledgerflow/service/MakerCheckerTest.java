package com.ledgerflow.service;

import com.ledgerflow.domain.FinancialAdjustment;
import com.ledgerflow.domain.RefundApproval;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.FinancialAdjustmentRepository;
import com.ledgerflow.repository.MerchantRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.RefundApprovalRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.LedgerFlowPrincipal;
import com.ledgerflow.security.TenantContextResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Maker-checker / separation of duties (SAAS §5.5): a user can never
 * approve their own refund request or their own adjustment.
 */
class MakerCheckerTest {

    private final UUID tenantId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private void authenticateAsManager() {
        LedgerFlowPrincipal principal = LedgerFlowPrincipal.forUser(
            userId, "manager", "manager@example.com", "Manager", "hash", true, List.of(),
            List.of(new LedgerFlowPrincipal.MembershipView(
                tenantId, "a", "A", "OPERATIONS_MANAGER", "ACTIVE")));
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    private final DeniedAttemptRecorder deniedRecorder = mock(DeniedAttemptRecorder.class);
    private final MerchantRepository merchants = mock(MerchantRepository.class);

    private AdjustmentService service(RefundApprovalRepository refunds,
                                      FinancialAdjustmentRepository adjustments) {
        AuthorizationService authz = mock(AuthorizationService.class);
        // The mocked authorizer grants the approval permission; the
        // self-approval rule is enforced in the service itself.
        return new AdjustmentService(refunds, adjustments,
            mock(PaymentRepository.class), mock(PaymentService.class),
            mock(LedgerService.class), mock(TenantContextResolver.class),
            authz, mock(AuditService.class), deniedRecorder, merchants,
            mock(IdempotencyService.class));
    }

    @Test
    void cannotApproveOwnRefundRequest() {
        authenticateAsManager();
        RefundApproval approval = new RefundApproval();
        approval.setId(UUID.randomUUID());
        approval.setTenantId(tenantId);
        approval.setRequestedBy(userId);
        approval.setStatus("PENDING");
        RefundApprovalRepository refunds = mock(RefundApprovalRepository.class);
        when(refunds.findByTenantIdAndId(tenantId, approval.getId()))
            .thenReturn(Optional.of(approval));
        AdjustmentService s = service(refunds, mock(FinancialAdjustmentRepository.class));
        ApiException ex = assertThrows(ApiException.class,
            () -> s.approveRefund(tenantId, approval.getId(), "ok"));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        // LF-004: the denial is recorded through the REQUIRES_NEW
        // recorder so it survives the rollback of this transaction.
        verify(deniedRecorder).recordDenied("REFUND_APPROVED", "RefundApproval",
            approval.getId().toString(),
            "A user cannot approve their own refund request", tenantId);
    }

    @Test
    void cannotRejectOwnRefundRequestAndDenialIsRecorded() {
        authenticateAsManager();
        RefundApproval approval = new RefundApproval();
        approval.setId(UUID.randomUUID());
        approval.setTenantId(tenantId);
        approval.setRequestedBy(userId);
        approval.setStatus("PENDING");
        RefundApprovalRepository refunds = mock(RefundApprovalRepository.class);
        when(refunds.findByTenantIdAndId(tenantId, approval.getId()))
            .thenReturn(Optional.of(approval));
        AdjustmentService s = service(refunds, mock(FinancialAdjustmentRepository.class));
        ApiException ex = assertThrows(ApiException.class,
            () -> s.rejectRefund(tenantId, approval.getId(), "no"));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        verify(deniedRecorder).recordDenied("REFUND_REJECTED", "RefundApproval",
            approval.getId().toString(),
            "A user cannot reject their own refund request", tenantId);
    }

    @Test
    void cannotApproveOwnAdjustment() {
        authenticateAsManager();
        FinancialAdjustment adjustment = new FinancialAdjustment();
        adjustment.setId(UUID.randomUUID());
        adjustment.setTenantId(tenantId);
        adjustment.setProposedBy(userId);
        adjustment.setStatus("PENDING");
        FinancialAdjustmentRepository adjustments = mock(FinancialAdjustmentRepository.class);
        when(adjustments.findByTenantIdAndId(tenantId, adjustment.getId()))
            .thenReturn(Optional.of(adjustment));
        AdjustmentService s = service(mock(RefundApprovalRepository.class), adjustments);
        ApiException ex = assertThrows(ApiException.class,
            () -> s.approveAdjustment(tenantId, adjustment.getId(), "ok"));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        verify(deniedRecorder).recordDenied("ADJUSTMENT_APPROVED",
            "FinancialAdjustment", adjustment.getId().toString(),
            "A user cannot approve their own adjustment", tenantId);
    }

    @Test
    void cannotRejectOwnAdjustmentAndDenialIsRecorded() {
        authenticateAsManager();
        FinancialAdjustment adjustment = new FinancialAdjustment();
        adjustment.setId(UUID.randomUUID());
        adjustment.setTenantId(tenantId);
        adjustment.setProposedBy(userId);
        adjustment.setStatus("PENDING");
        FinancialAdjustmentRepository adjustments = mock(FinancialAdjustmentRepository.class);
        when(adjustments.findByTenantIdAndId(tenantId, adjustment.getId()))
            .thenReturn(Optional.of(adjustment));
        AdjustmentService s = service(mock(RefundApprovalRepository.class), adjustments);
        ApiException ex = assertThrows(ApiException.class,
            () -> s.rejectAdjustment(tenantId, adjustment.getId(), "no"));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        verify(deniedRecorder).recordDenied("ADJUSTMENT_REJECTED",
            "FinancialAdjustment", adjustment.getId().toString(),
            "A user cannot reject their own adjustment", tenantId);
    }

    @Test
    void proposeAdjustmentWithUnknownMerchantIs404Not500() {
        // LF-010: unknown merchantId used to hit the FK at flush (500).
        authenticateAsManager();
        when(merchants.findByTenantIdAndId(any(), any())).thenReturn(Optional.empty());
        AdjustmentService s = service(mock(RefundApprovalRepository.class),
            mock(FinancialAdjustmentRepository.class));
        ApiException ex = assertThrows(ApiException.class,
            () -> s.proposeAdjustment(tenantId, UUID.randomUUID(), 1000,
                "CREDIT_MERCHANT", "correction"));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
    }

    @Test
    void cannotApproveAlreadyDecidedRefund() {
        authenticateAsManager();
        UUID otherUser = UUID.randomUUID();
        RefundApproval approval = new RefundApproval();
        approval.setId(UUID.randomUUID());
        approval.setTenantId(tenantId);
        approval.setRequestedBy(otherUser);
        approval.setStatus("REJECTED");
        RefundApprovalRepository refunds = mock(RefundApprovalRepository.class);
        when(refunds.findByTenantIdAndId(tenantId, approval.getId()))
            .thenReturn(Optional.of(approval));
        AdjustmentService s = service(refunds, mock(FinancialAdjustmentRepository.class));
        ApiException ex = assertThrows(ApiException.class,
            () -> s.approveRefund(tenantId, approval.getId(), "ok"));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
    }
}
