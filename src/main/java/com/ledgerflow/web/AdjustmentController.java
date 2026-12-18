package com.ledgerflow.web;

import com.ledgerflow.dto.AuthDtos.AdjustmentRequest;
import com.ledgerflow.dto.AuthDtos.AdjustmentView;
import com.ledgerflow.dto.AuthDtos.DecideRequest;
import com.ledgerflow.dto.AuthDtos.RefundApprovalView;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.security.TenantContextResolver;
import com.ledgerflow.service.AdjustmentService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Maker-checker endpoints (SAAS §5.5): high-value refund approvals and
 * manual financial adjustments. The tenant is resolved from the caller's
 * session / header, never from the body.
 */
@RestController
@RequestMapping("/api/v1")
public class AdjustmentController {

    private final AdjustmentService adjustmentService;
    private final TenantContextResolver resolver;

    public AdjustmentController(AdjustmentService adjustmentService,
                                TenantContextResolver resolver) {
        this.adjustmentService = adjustmentService;
        this.resolver = resolver;
    }

    @GetMapping("/refunds/approvals")
    public List<RefundApprovalView> listRefundApprovals(
            @RequestParam(required = false) String status) {
        return adjustmentService.listRefundApprovals(resolver.resolveTenantId(), status);
    }

    @PostMapping("/refunds/approvals/{id}/approve")
    public PaymentResponse approveRefund(@PathVariable UUID id,
                                         @Valid @RequestBody DecideRequest req) {
        return adjustmentService.approveRefund(resolver.resolveTenantId(), id, req.reason());
    }

    @PostMapping("/refunds/approvals/{id}/reject")
    public RefundApprovalView rejectRefund(@PathVariable UUID id,
                                           @Valid @RequestBody DecideRequest req) {
        return adjustmentService.rejectRefund(resolver.resolveTenantId(), id, req.reason());
    }

    @PostMapping("/adjustments")
    public ResponseEntity<AdjustmentView> proposeAdjustment(
            @Valid @RequestBody AdjustmentRequest req) {
        return ResponseEntity.status(201).body(adjustmentService.proposeAdjustment(
            resolver.resolveTenantId(), req.merchantId(), req.amountPaise(),
            req.direction(), req.reason()));
    }

    @GetMapping("/adjustments")
    public List<AdjustmentView> listAdjustments(@RequestParam(required = false) String status) {
        return adjustmentService.listAdjustments(resolver.resolveTenantId(), status);
    }

    @PostMapping("/adjustments/{id}/approve")
    public AdjustmentView approveAdjustment(@PathVariable UUID id,
                                            @Valid @RequestBody DecideRequest req) {
        return adjustmentService.approveAdjustment(resolver.resolveTenantId(), id, req.reason());
    }

    @PostMapping("/adjustments/{id}/reject")
    public AdjustmentView rejectAdjustment(@PathVariable UUID id,
                                           @Valid @RequestBody DecideRequest req) {
        return adjustmentService.rejectAdjustment(resolver.resolveTenantId(), id, req.reason());
    }
}
