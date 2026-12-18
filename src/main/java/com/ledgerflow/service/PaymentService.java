package com.ledgerflow.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerflow.domain.AttemptStatus;
import com.ledgerflow.domain.AttemptType;
import com.ledgerflow.domain.Money;
import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.PaymentAttempt;
import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.dto.Dtos.CreatePaymentRequest;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.dto.Dtos.PaymentActionRequest;
import com.ledgerflow.dto.Dtos.PaymentResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.domain.RefundApproval;
import com.ledgerflow.repository.PaymentAttemptRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.RefundApprovalRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextHolder;
import com.ledgerflow.security.TenantContextResolver;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Payment lifecycle + ledger posting. Every mutating method:
 *  1. honours Idempotency-Key (replay or 409),
 *  2. locks the payment row (pessimistic write) so concurrent operations serialise,
 *  3. validates the lifecycle transition,
 *  4. changes state AND posts the balanced journal entry in ONE transaction,
 *  5. records the attempt and an audit log entry.
 */
@Service
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final PaymentAttemptRepository attemptRepository;
    private final MerchantService merchantService;
    private final LedgerService ledgerService;
    private final IdempotencyService idempotencyService;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final TenantContextResolver resolver;
    private final AuthorizationService authz;
    private final MerchantScopeService scope;
    private final RefundApprovalRepository refundApprovalRepository;

    public PaymentService(PaymentRepository paymentRepository,
                          PaymentAttemptRepository attemptRepository,
                          MerchantService merchantService,
                          LedgerService ledgerService,
                          IdempotencyService idempotencyService,
                          AuditService auditService,
                          ObjectMapper objectMapper,
                          TenantContextResolver resolver,
                          AuthorizationService authz,
                          MerchantScopeService scope,
                          RefundApprovalRepository refundApprovalRepository) {
        this.paymentRepository = paymentRepository;
        this.attemptRepository = attemptRepository;
        this.merchantService = merchantService;
        this.ledgerService = ledgerService;
        this.idempotencyService = idempotencyService;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.resolver = resolver;
        this.authz = authz;
        this.scope = scope;
        this.refundApprovalRepository = refundApprovalRepository;
    }

    private UUID tenantId() {
        return resolver.resolveTenantId();
    }

    // ------------------------------------------------------------ create
    @Transactional
    public PaymentResponse createPayment(CreatePaymentRequest req, String idempotencyKey) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.PAYMENTS_CREATE);
        scope.requireMerchantAccess(tenantId, req.merchantId());
        String body = req.merchantId() + "|" + req.merchantReference() + "|" + req.amountPaise();
        String hash = IdempotencyService.sha256Hex(body);
        Optional<PaymentResponse> replay = idempotencyService.replay(
            idempotencyKey, req.merchantId().toString(), "CREATE_PAYMENT", hash, PaymentResponse.class);
        if (replay.isPresent()) return replay.get();

        if (!Money.CURRENCY.equals(req.currency() == null ? Money.CURRENCY : req.currency())) {
            throw ApiException.badRequest("Only INR is supported in v1");
        }
        var merchant = merchantService.getOrThrow(req.merchantId());
        if (!"ACTIVE".equals(merchant.getStatus())) {
            throw ApiException.unprocessable("Merchant is not ACTIVE: " + merchant.getMerchantCode());
        }
        if (paymentRepository.existsByTenantIdAndMerchantIdAndMerchantReference(tenantId, req.merchantId(), req.merchantReference())) {
            throw ApiException.conflict("Payment reference already exists for this merchant: " + req.merchantReference());
        }
        Payment payment = new Payment();
        payment.setTenantId(tenantId);
        payment.setMerchant(merchant);
        payment.setMerchantReference(req.merchantReference());
        payment.setAmountPaise(req.amountPaise());
        payment.setStatus(PaymentStatus.CREATED);
        payment = paymentRepository.save(payment);
        PaymentResponse response = toResponse(payment);
        try {
            idempotencyService.store(idempotencyKey, req.merchantId().toString(),
                "CREATE_PAYMENT", hash, response, HttpStatus.CREATED.value());
        } catch (DataIntegrityViolationException e) {
            // A concurrent request with the same key won the race: replay its result.
            return idempotencyService.replay(idempotencyKey, req.merchantId().toString(),
                    "CREATE_PAYMENT", hash, PaymentResponse.class)
                .orElseThrow(() -> ApiException.conflict("Duplicate idempotency key"));
        }
        auditService.log("PAYMENT_CREATED", "Payment", payment.getId().toString(),
            "Payment " + payment.getMerchantReference() + " " + Money.format(payment.getAmountPaise()));
        return response;
    }

    // ------------------------------------------------------------ read
    @Transactional(readOnly = true)
    public PaymentResponse getPayment(UUID id) {
        UUID tenantId = tenantId();
        authz.requirePermission(tenantId, Permissions.PAYMENTS_READ);
        Payment payment = findOrThrow(id);
        scope.requireMerchantAccess(tenantId, payment.getMerchant().getId());
        return toResponse(payment);
    }

    @Transactional(readOnly = true)
    public PageResponse<PaymentResponse> listPayments(UUID merchantId, PaymentStatus status, Pageable pageable) {
        UUID tenantId = tenantId();
        authz.requirePermission(tenantId, Permissions.PAYMENTS_READ);
        java.util.Set<UUID> allowed = scope.assignedMerchantIds(tenantId);
        if (merchantId != null) scope.requireMerchantAccess(tenantId, merchantId);
        Page<Payment> page;
        if (allowed != null) {
            // Merchant viewer (or merchant-scoped API credential): only
            // assigned merchants, even when no merchant filter was passed.
            if (allowed.isEmpty()) {
                page = Page.empty(pageable);
            } else if (merchantId != null) {
                page = status != null
                    ? paymentRepository.findByTenantIdAndMerchantIdAndStatus(tenantId, merchantId, status, pageable)
                    : paymentRepository.findByTenantIdAndMerchantId(tenantId, merchantId, pageable);
            } else if (status != null) {
                page = paymentRepository.findByTenantIdAndMerchantIdInAndStatus(tenantId, allowed, status, pageable);
            } else {
                page = paymentRepository.findByTenantIdAndMerchantIdIn(tenantId, allowed, pageable);
            }
        } else if (merchantId != null) {
            page = status != null
                ? paymentRepository.findByTenantIdAndMerchantIdAndStatus(tenantId, merchantId, status, pageable)
                : paymentRepository.findByTenantIdAndMerchantId(tenantId, merchantId, pageable);
        } else if (status != null) {
            page = paymentRepository.findByTenantIdAndStatus(tenantId, status, pageable);
        } else {
            page = paymentRepository.findByTenantId(tenantId, pageable);
        }
        return new PageResponse<>(page.map(PaymentService::toResponse).getContent(),
            page.getNumber(), page.getSize(), page.getTotalElements(), page.getTotalPages());
    }

    // ------------------------------------------------------------ authorize
    @Transactional
    public PaymentResponse authorize(UUID id, PaymentActionRequest req, String idempotencyKey) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.PAYMENTS_AUTHORIZE);
        String hash = IdempotencyService.sha256Hex("AUTHORIZE|" + id + "|" + (req == null ? "" : req.amountPaise()));
        Optional<PaymentResponse> replay = idempotencyService.replay(
            idempotencyKey, id.toString(), "AUTHORIZE", hash, PaymentResponse.class);
        if (replay.isPresent()) return replay.get();

        Payment payment = lockOrThrow(id);
        scope.requireMerchantAccess(tenantId, payment.getMerchant().getId());
        payment.getStatus().checkTransitionTo(PaymentStatus.AUTHORIZED);
        if (req != null && Boolean.TRUE.equals(req.simulateFailure())) {
            recordAttempt(payment, AttemptType.AUTHORIZATION, AttemptStatus.FAILED,
                payment.getAmountPaise(), "Simulated processor declined the authorisation");
            payment.setStatus(PaymentStatus.FAILED);
            paymentRepository.save(payment);
            throw ApiException.unprocessable("Simulated processor declined the authorisation");
        }
        payment.setStatus(PaymentStatus.AUTHORIZED);
        payment.setAuthorizedAt(Instant.now());
        payment = paymentRepository.save(payment);
        recordAttempt(payment, AttemptType.AUTHORIZATION, AttemptStatus.SUCCESS,
            payment.getAmountPaise(), null);
        PaymentResponse response = toResponse(payment);
        storeIdempotency(idempotencyKey, id, "AUTHORIZE", hash, response);
        auditService.log("PAYMENT_AUTHORIZED", "Payment", id.toString(), "Authorised " + Money.format(payment.getAmountPaise()));
        return response;
    }

    // ------------------------------------------------------------ capture
    @Transactional
    public PaymentResponse capture(UUID id, PaymentActionRequest req, String idempotencyKey) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.PAYMENTS_CAPTURE);
        long amount = req != null && req.amountPaise() != null ? req.amountPaise() : -1;
        String hash = IdempotencyService.sha256Hex("CAPTURE|" + id + "|" + amount);
        Optional<PaymentResponse> replay = idempotencyService.replay(
            idempotencyKey, id.toString(), "CAPTURE", hash, PaymentResponse.class);
        if (replay.isPresent()) return replay.get();

        Payment payment = lockOrThrow(id);
        scope.requireMerchantAccess(tenantId, payment.getMerchant().getId());
        payment.getStatus().checkTransitionTo(PaymentStatus.CAPTURED);
        long captureAmount = amount == -1 ? payment.getAmountPaise() : amount;
        if (captureAmount <= 0 || captureAmount > payment.getAmountPaise()) {
            throw ApiException.badRequest("Capture amount must be between 1 and " + payment.getAmountPaise() + " paise");
        }
        if (req != null && Boolean.TRUE.equals(req.simulateFailure())) {
            recordAttempt(payment, AttemptType.CAPTURE, AttemptStatus.FAILED,
                captureAmount, "Simulated processor failed the capture");
            throw ApiException.unprocessable("Simulated processor failed the capture");
        }
        payment.setCapturedPaise(captureAmount);
        payment.setFeePaise(Money.feeFor(captureAmount));
        payment.setStatus(PaymentStatus.CAPTURED);
        payment.setCapturedAt(Instant.now());
        payment = paymentRepository.save(payment);
        // Ledger posting happens in the same transaction: a posting failure
        // rolls back the status change too.
        ledgerService.postCapture(payment);
        recordAttempt(payment, AttemptType.CAPTURE, AttemptStatus.SUCCESS, captureAmount, null);
        PaymentResponse response = toResponse(payment);
        storeIdempotency(idempotencyKey, id, "CAPTURE", hash, response);
        auditService.log("PAYMENT_CAPTURED", "Payment", id.toString(),
            "Captured " + Money.format(captureAmount) + ", fee " + Money.format(payment.getFeePaise()));
        return response;
    }

    // ------------------------------------------------------------ void
    @Transactional
    public PaymentResponse voidPayment(UUID id, String idempotencyKey) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.PAYMENTS_VOID);
        String hash = IdempotencyService.sha256Hex("VOID|" + id);
        Optional<PaymentResponse> replay = idempotencyService.replay(
            idempotencyKey, id.toString(), "VOID", hash, PaymentResponse.class);
        if (replay.isPresent()) return replay.get();

        Payment payment = lockOrThrow(id);
        scope.requireMerchantAccess(tenantId, payment.getMerchant().getId());
        payment.getStatus().checkTransitionTo(PaymentStatus.VOIDED);
        payment.setStatus(PaymentStatus.VOIDED);
        payment = paymentRepository.save(payment);
        recordAttempt(payment, AttemptType.VOID, AttemptStatus.SUCCESS, null, null);
        PaymentResponse response = toResponse(payment);
        storeIdempotency(idempotencyKey, id, "VOID", hash, response);
        auditService.log("PAYMENT_VOIDED", "Payment", id.toString(), "Authorisation voided");
        return response;
    }

    // ------------------------------------------------------------ refund
    @Transactional
    public PaymentResponse refund(UUID id, PaymentActionRequest req, String idempotencyKey) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.REFUNDS_REQUEST);
        long amount = req != null && req.amountPaise() != null ? req.amountPaise() : -1;
        String hash = IdempotencyService.sha256Hex("REFUND|" + id + "|" + amount);
        Optional<PaymentResponse> replay = idempotencyService.replay(
            idempotencyKey, id.toString(), "REFUND", hash, PaymentResponse.class);
        if (replay.isPresent()) return replay.get();

        Payment payment = lockOrThrow(id);
        scope.requireMerchantAccess(tenantId, payment.getMerchant().getId());
        if (payment.getStatus() != PaymentStatus.CAPTURED
                && payment.getStatus() != PaymentStatus.PARTIALLY_REFUNDED) {
            throw new IllegalStateException("Invalid payment transition: " + payment.getStatus() + " -> refund");
        }
        // v1 policy: no refunds after settlement. The money has left the building.
        if (payment.getSettlementBatch() != null) {
            throw ApiException.conflict("Refunds after settlement are rejected in v1 (payment already settled)");
        }
        long refundAmount = amount == -1 ? payment.refundablePaise() : amount;
        if (refundAmount <= 0 || refundAmount > payment.refundablePaise()) {
            throw ApiException.badRequest("Refund amount must be between 1 and "
                + payment.refundablePaise() + " paise (refundable)");
        }
        // Maker-checker (SAAS §5.5): above the tenant threshold a refund
        // is never executed by its requester — not even by a manager.
        // It waits for a DIFFERENT Operations Manager to approve it.
        long threshold = resolver.refundApprovalThresholdPaise();
        if (refundAmount > threshold) {
            var principal = TenantContextResolver.currentPrincipal();
            RefundApproval approval = new RefundApproval();
            approval.setTenantId(tenantId);
            approval.setPaymentId(id);
            approval.setMerchantId(payment.getMerchant().getId());
            approval.setAmountPaise(refundAmount);
            approval.setRequestedBy(principal == null ? new UUID(0L, 0L) : principal.getUserId());
            approval.setRequestedByEmail(principal == null ? "system" : principal.getUsername());
            refundApprovalRepository.save(approval);
            auditService.logRich("REFUND_APPROVAL_REQUESTED", "RefundApproval",
                approval.getId().toString(),
                "Refund of " + refundAmount + " paise exceeds the approval threshold "
                    + threshold + " paise; approval required",
                tenantId, "SUCCESS", null, null);
            throw new ApiException(org.springframework.http.HttpStatus.ACCEPTED,
                "Refund of " + com.ledgerflow.domain.Money.format(refundAmount)
                    + " exceeds the approval threshold and needs an Operations Manager "
                    + "to approve it (approval " + approval.getId() + ")");
        }
        return executeRefund(id, refundAmount, idempotencyKey,
            req != null && Boolean.TRUE.equals(req.simulateFailure()));
    }

    /**
     * Executes a refund that has already passed the threshold / approval
     * checks. Called by {@link #refund} for below-threshold refunds and
     * by AdjustmentService after a manager approves a high-value refund.
     */
    @Transactional
    public PaymentResponse executeRefund(UUID id, long refundAmount, String idempotencyKey,
                                        boolean simulateFailure) {
        String hash = IdempotencyService.sha256Hex("REFUND|" + id + "|" + refundAmount);
        Optional<PaymentResponse> replay = idempotencyService.replay(
            idempotencyKey, id.toString(), "REFUND", hash, PaymentResponse.class);
        if (replay.isPresent()) return replay.get();

        Payment payment = lockOrThrow(id);
        if (payment.getStatus() != PaymentStatus.CAPTURED
                && payment.getStatus() != PaymentStatus.PARTIALLY_REFUNDED) {
            throw new IllegalStateException("Invalid payment transition: " + payment.getStatus() + " -> refund");
        }
        if (payment.getSettlementBatch() != null) {
            throw ApiException.conflict("Refunds after settlement are rejected in v1 (payment already settled)");
        }
        if (refundAmount <= 0 || refundAmount > payment.refundablePaise()) {
            throw ApiException.badRequest("Refund amount must be between 1 and "
                + payment.refundablePaise() + " paise (refundable)");
        }
        if (simulateFailure) {
            recordAttempt(payment, AttemptType.REFUND, AttemptStatus.FAILED,
                refundAmount, "Simulated processor failed the refund");
            throw ApiException.unprocessable("Simulated processor failed the refund");
        }
        long feeRefund = Money.feeRefundFor(refundAmount);
        payment.setRefundedPaise(payment.getRefundedPaise() + refundAmount);
        payment.setStatus(payment.getRefundedPaise() == payment.getCapturedPaise()
            ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED);
        payment = paymentRepository.save(payment);
        ledgerService.postRefund(payment, refundAmount, feeRefund);
        recordAttempt(payment, AttemptType.REFUND, AttemptStatus.SUCCESS, refundAmount, null);
        PaymentResponse response = toResponse(payment);
        storeIdempotency(idempotencyKey, id, "REFUND", hash, response);
        auditService.log("PAYMENT_REFUNDED", "Payment", id.toString(),
            "Refunded " + Money.format(refundAmount) + ", fee refund " + Money.format(feeRefund));
        return response;
    }

    // ------------------------------------------------------------ helpers
    private Payment findOrThrow(UUID id) {
        return paymentRepository.findByTenantIdAndId(tenantId(), id)
            .orElseThrow(() -> ApiException.notFound("Payment " + id));
    }

    private Payment lockOrThrow(UUID id) {
        return paymentRepository.findByTenantIdAndIdForUpdate(tenantId(), id)
            .orElseThrow(() -> ApiException.notFound("Payment " + id));
    }

    private void recordAttempt(Payment payment, AttemptType type, AttemptStatus status,
                               Long amount, String reason) {
        PaymentAttempt attempt = new PaymentAttempt();
        attempt.setTenantId(payment.getTenantId());
        attempt.setPayment(payment);
        attempt.setType(type);
        attempt.setStatus(status);
        attempt.setAmountPaise(amount);
        attempt.setReason(reason);
        attemptRepository.save(attempt);
    }

    private void storeIdempotency(String key, UUID scope, String operation, String hash, Object response) {
        try {
            idempotencyService.store(key, scope.toString(), operation, hash, response, HttpStatus.OK.value());
        } catch (DataIntegrityViolationException e) {
            // Concurrent duplicate won the race; the replay path in the next
            // call returns the stored response. Nothing to do here.
        }
    }

    public static PaymentResponse toResponse(Payment p) {
        return new PaymentResponse(
            p.getId(),
            p.getMerchant().getId(),
            p.getMerchantReference(),
            p.getAmountPaise(), p.getCurrency(), p.getStatus().name(),
            p.getCapturedPaise(), p.getRefundedPaise(), p.getFeePaise(),
            p.refundablePaise(), p.netPayablePaise(),
            p.getAuthorizedAt(), p.getCapturedAt(),
            p.getSettlementBatch() == null ? null : p.getSettlementBatch().getId(),
            p.getCreatedAt());
    }

    /** For tests: serialise a response exactly as the API would. */
    public String toJson(PaymentResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
