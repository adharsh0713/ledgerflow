package com.ledgerflow.web;

import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.service.PaymentService;
import jakarta.validation.Valid;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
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

@RestController
@RequestMapping("/api/v1/payments")
public class PaymentController {

    private final PaymentService paymentService;

    public PaymentController(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping
    public ResponseEntity<PaymentResponse> create(
            @Valid @RequestBody CreatePaymentRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(paymentService.createPayment(req, idempotencyKey));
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
        return paymentService.listPayments(merchantId, status, PageRequest.of(page, size));
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/{id}/authorize")
    public PaymentResponse authorize(@PathVariable UUID id,
            @RequestBody(required = false) PaymentActionRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return paymentService.authorize(id, req, idempotencyKey);
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/{id}/capture")
    public PaymentResponse capture(@PathVariable UUID id,
            @RequestBody(required = false) PaymentActionRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return paymentService.capture(id, req, idempotencyKey);
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/{id}/void")
    public PaymentResponse voidPayment(@PathVariable UUID id,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return paymentService.voidPayment(id, idempotencyKey);
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/{id}/refund")
    public PaymentResponse refund(@PathVariable UUID id,
            @RequestBody(required = false) PaymentActionRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return paymentService.refund(id, req, idempotencyKey);
    }
}
