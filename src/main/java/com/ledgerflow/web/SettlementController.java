package com.ledgerflow.web;

import com.ledgerflow.dto.Dtos.CreateSettlementRequest;
import com.ledgerflow.dto.Dtos.CursorPageResponse;
import com.ledgerflow.dto.Dtos.SettlementSummaryResponse;
import com.ledgerflow.dto.Dtos.PayoutAttemptResponse;
import com.ledgerflow.dto.Dtos.PayoutRequest;
import com.ledgerflow.dto.Dtos.SettlementPreviewResponse;
import com.ledgerflow.dto.Dtos.SettlementResponse;
import com.ledgerflow.security.ApiRateLimiter;
import com.ledgerflow.service.AuditService;
import com.ledgerflow.service.CommandResult;
import com.ledgerflow.service.PayoutService;
import com.ledgerflow.service.RetryHelper;
import com.ledgerflow.service.SettlementService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Settlements and the simulated payout lifecycle. Creation is idempotent
 * on the Idempotency-Key header: a replay returns the STORED status and
 * the ORIGINAL batch (not a 409), with no second allocation. Transient
 * DB failures are retried only when an Idempotency-Key is present
 * (see docs/RETRY_POLICY.md). Preview creates nothing.
 */
@RestController
@RequestMapping("/api/v1/settlements")
public class SettlementController {

    private final SettlementService settlementService;
    private final PayoutService payoutService;
    private final ApiRateLimiter rateLimiter;

    public SettlementController(SettlementService settlementService, PayoutService payoutService,
                                ApiRateLimiter rateLimiter) {
        this.settlementService = settlementService;
        this.payoutService = payoutService;
        this.rateLimiter = rateLimiter;
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping
    public ResponseEntity<SettlementResponse> create(
            @Valid @RequestBody CreateSettlementRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        CommandResult<SettlementResponse> result;
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            result = RetryHelper.executeWithTransientRetry(
                () -> settlementService.createSettlement(req, idempotencyKey));
        } else {
            result = settlementService.createSettlement(req, idempotencyKey);
        }
        return ResponseEntity.status(result.httpStatus()).body(result.body());
    }

    /**
     * Settlement list : newest first, keyset-paged
     * like the payments timeline. Merchant viewers see only their
     * assigned merchants; each row carries the latest payout status
     * ("NONE" when no payout was attempted).
     */
    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping
    public CursorPageResponse<SettlementSummaryResponse> list(
            @RequestParam(required = false) UUID merchantId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int size) {
        rateLimiter.checkList(AuditService.currentActor(), "settlements");
        return settlementService.listSettlements(merchantId, status, cursor, size);
    }

    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/{id}")
    public SettlementResponse get(@PathVariable String id) {
        return settlementService.getSettlement(id);
    }

    /** What a settlement WOULD contain, without creating anything. */
    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @PostMapping("/preview")
    public SettlementPreviewResponse preview(@Valid @RequestBody CreateSettlementRequest req) {
        return settlementService.previewSettlement(req);
    }

    /** Create (and execute, simulated) a payout attempt for a COMPLETED batch. */
    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/{id}/payouts")
    public ResponseEntity<PayoutAttemptResponse> createPayout(
            @PathVariable UUID id,
            @RequestBody(required = false) PayoutRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        CommandResult<PayoutAttemptResponse> result;
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            result = RetryHelper.executeWithTransientRetry(
                () -> payoutService.createPayoutAttempt(id, req, idempotencyKey));
        } else {
            result = payoutService.createPayoutAttempt(id, req, idempotencyKey);
        }
        return ResponseEntity.status(result.httpStatus()).body(result.body());
    }

    /** Attempt history for a batch, oldest first. Attempts are never deleted. */
    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/{id}/payouts")
    public List<PayoutAttemptResponse> listPayouts(@PathVariable UUID id) {
        rateLimiter.checkList(AuditService.currentActor(), "payouts");
        return payoutService.listPayoutAttempts(id);
    }

    /** Abandon the payout after failed attempts. Moves the batch to FAILED (terminal). */
    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/{id}/payouts/abandon")
    public SettlementResponse abandonPayout(@PathVariable UUID id) {
        return payoutService.abandonPayout(id);
    }
}
