package com.ledgerflow.web;

import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.CursorPageResponse;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.security.ApiRateLimiter;
import com.ledgerflow.service.AuditService;
import com.ledgerflow.service.CommandResult;
import com.ledgerflow.service.PaymentService;
import com.ledgerflow.service.RetryHelper;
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

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Payment commands. Writes are idempotent on the Idempotency-Key header:
 * a replay returns the STORED status and body. Transient DB failures
 * (deadlock / serialization, SQLSTATE 40P01 / 40001) are retried with
 * jitter and a bound — but only when an Idempotency-Key is present, so
 * the retried operation is provably the same logical operation
 * (see docs/RETRY_POLICY.md).
 */
@RestController
@RequestMapping("/api/v1/payments")
public class PaymentController {

    private final PaymentService paymentService;
    private final ApiRateLimiter rateLimiter;

    public PaymentController(PaymentService paymentService, ApiRateLimiter rateLimiter) {
        this.paymentService = paymentService;
        this.rateLimiter = rateLimiter;
    }

    private static <T> CommandResult<T> run(Supplier<CommandResult<T>> work, String idempotencyKey) {
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            return RetryHelper.executeWithTransientRetry(work::get);
        }
        return work.get();
    }

    private static <T> ResponseEntity<T> respond(CommandResult<T> result) {
        return ResponseEntity.status(result.httpStatus()).body(result.body());
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping
    public ResponseEntity<PaymentResponse> create(
            @Valid @RequestBody CreatePaymentRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        rateLimiter.checkWrite(AuditService.currentActor());
        return respond(run(() -> paymentService.createPayment(req, idempotencyKey), idempotencyKey));
    }

    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/{id}")
    public PaymentResponse get(@PathVariable UUID id) {
        return paymentService.getPayment(id);
    }

    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping
    public PageResponse<PaymentResponse> list(
            @RequestParam(required = false) UUID merchantId,
            @RequestParam(required = false) PaymentStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        rateLimiter.checkList(AuditService.currentActor(), "payments");
        return paymentService.listPayments(merchantId, status, Pagination.of(page, size));
    }

    /**
     * Phase 3: keyset (cursor) timeline. Same rows as the offset list, but
     * stable under concurrent inserts: pass the previous page's
     * {@code nextCursor} to continue. Merchant-scoped callers must pass
     * {@code merchantId}.
     */
    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/timeline")
    public CursorPageResponse<PaymentResponse> timeline(
            @RequestParam(required = false) UUID merchantId,
            @RequestParam(required = false) PaymentStatus status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int size) {
        rateLimiter.checkList(AuditService.currentActor(), "payments-timeline");
        return paymentService.listPaymentsTimeline(merchantId, status, cursor, size);
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/{id}/authorize")
    public ResponseEntity<PaymentResponse> authorize(@PathVariable UUID id,
            @Valid @RequestBody(required = false) PaymentActionRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return respond(run(() -> paymentService.authorize(id, req, idempotencyKey), idempotencyKey));
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/{id}/capture")
    public ResponseEntity<PaymentResponse> capture(@PathVariable UUID id,
            @Valid @RequestBody(required = false) PaymentActionRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return respond(run(() -> paymentService.capture(id, req, idempotencyKey), idempotencyKey));
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/{id}/void")
    public ResponseEntity<PaymentResponse> voidPayment(@PathVariable UUID id,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return respond(run(() -> paymentService.voidPayment(id, idempotencyKey), idempotencyKey));
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/{id}/refund")
    public ResponseEntity<PaymentResponse> refund(@PathVariable UUID id,
            @Valid @RequestBody(required = false) PaymentActionRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return respond(run(() -> paymentService.refund(id, req, idempotencyKey), idempotencyKey));
    }
}
