package com.ledgerflow.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.ledgerflow.domain.AttemptStatus;
import com.ledgerflow.domain.AttemptType;
import com.ledgerflow.domain.Money;
import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.PaymentAttempt;
import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.dto.Dtos;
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
import com.ledgerflow.security.SandboxLimits;
import com.ledgerflow.security.TenantContextResolver;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Payment lifecycle + ledger posting. Every mutating method:
 *  1. honours Idempotency-Key (claim / replay / 409 — see
 *     {@link IdempotencyService}; a replay returns the STORED status),
 *  2. locks the payment row (pessimistic write) so concurrent operations serialise,
 *  3. validates the lifecycle transition,
 *  4. changes state AND posts the balanced journal entry in ONE transaction,
 *  5. records the attempt, an audit log entry and an outbox event.
 *
 * <p>Time comes from the injected {@link Clock}, never {@code Instant.now()}
 * inline, so tests can fix time. Refund approvals above the tenant
 * threshold are recorded in their own REQUIRES_NEW transaction: the
 * refund method answers 202 by throwing, which rolls its own transaction
 * back, and the approval must survive that (Phase 1 stored the approval
 * in the same transaction and it was silently lost).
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
    private final OutboxService outboxService;
    private final Clock clock;
    private final TransactionTemplate requiresNew;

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
                          RefundApprovalRepository refundApprovalRepository,
                          OutboxService outboxService,
                          Clock clock,
                          PlatformTransactionManager transactionManager) {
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
        this.outboxService = outboxService;
        this.clock = clock;
        this.requiresNew = new TransactionTemplate(transactionManager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private UUID tenantId() {
        return resolver.resolveTenantId();
    }

    // ------------------------------------------------------------ create
    @Transactional
    public CommandResult<PaymentResponse> createPayment(CreatePaymentRequest req, String idempotencyKey) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.PAYMENTS_CREATE);
        authz.requireSandboxCapacity(tenantId, "payments",
            paymentRepository.countByTenantId(tenantId), SandboxLimits.MAX_PAYMENTS);
        scope.requireMerchantAccess(tenantId, req.merchantId());
        String currency = req.currency() == null ? Money.CURRENCY : req.currency();
        String canonical = idempotencyService.canonicalHash(IdempotencyService.fields(
            "merchantId", req.merchantId().toString(),
            "merchantReference", req.merchantReference(),
            "amountPaise", req.amountPaise(),
            "currency", currency));
        String legacy = IdempotencyService.legacyHash(req.merchantId().toString(),
            req.merchantReference(), String.valueOf(req.amountPaise()));
        var claim = idempotencyService.claim(idempotencyKey, req.merchantId().toString(),
            "CREATE_PAYMENT", canonical, legacy, PaymentResponse.class);
        if (claim.replayed()) return CommandResult.replayed(claim.body(), claim.httpStatus());
        idempotencyService.releaseOnRollback(idempotencyKey, req.merchantId().toString(),
            "CREATE_PAYMENT", canonical, legacy);

        if (!Money.CURRENCY.equals(currency)) {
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
        payment = paymentRepository.save(payment);
        PaymentResponse response = toResponse(payment);
        idempotencyService.complete(idempotencyKey, req.merchantId().toString(),
            "CREATE_PAYMENT", canonical, legacy, response, HttpStatus.CREATED.value());
        auditService.log("PAYMENT_CREATED", "Payment", payment.getId().toString(),
            "Payment " + payment.getMerchantReference() + " " + Money.format(payment.getAmountPaise()));
        return CommandResult.created(response);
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

    /**
     * Phase 3: keyset (cursor) pagination for the high-volume payment
     * timeline. Ordered by (createdAt, id); the cursor is the last row
     * returned, so inserts elsewhere in the timeline never shift the page
     * (offset pagination skips or repeats rows when new payments arrive).
     * Merchant-scoped callers must pass merchantId: the keyset query is
     * single-merchant, and a viewer with several merchants has no single
     * timeline to page. Size is clamped to {@code Pagination.MAX_PAGE_SIZE}.
     */
    @Transactional(readOnly = true)
    public Dtos.CursorPageResponse<PaymentResponse> listPaymentsTimeline(
            UUID merchantId, PaymentStatus status, String cursor, int size) {
        UUID tenantId = tenantId();
        authz.requirePermission(tenantId, Permissions.PAYMENTS_READ);
        java.util.Set<UUID> allowed = scope.assignedMerchantIds(tenantId);
        if (allowed != null) {
            if (merchantId == null) {
                throw ApiException.badRequest(
                    "merchantId is required for the payment timeline for merchant-scoped callers");
            }
            scope.requireMerchantAccess(tenantId, merchantId);
        } else if (merchantId != null) {
            scope.requireMerchantAccess(tenantId, merchantId);
        }
        int safeSize = Math.max(1, Math.min(size, com.ledgerflow.web.Pagination.MAX_PAGE_SIZE));
        org.springframework.data.domain.Pageable pageable =
            org.springframework.data.domain.PageRequest.of(0, safeSize);
        List<Payment> rows;
        if (cursor == null || cursor.isBlank()) {
            rows = paymentRepository.findTimelineFirst(tenantId, merchantId, status, pageable);
        } else {
            KeysetCursor.Position after = KeysetCursor.decode(cursor);
            rows = paymentRepository.findTimelineAfter(tenantId, merchantId, status,
                after.createdAt(), after.id(), pageable);
        }
        String nextCursor = rows.size() < safeSize ? null : encodeCursor(rows.get(rows.size() - 1));
        return new Dtos.CursorPageResponse<>(
            rows.stream().map(PaymentService::toResponse).toList(), safeSize, nextCursor);
    }

    /**
     * Cursor = base64url("<createdAt ISO-8601 instant>|<payment id>"),
     * full precision via {@link KeysetCursor}. The previous epoch-millis
     * form truncated createdAt and repeated the last row of each page;
     * legacy cursors still decode (see KeysetCursor).
     */
    public static String encodeCursor(Payment p) {
        return KeysetCursor.encode(p.getCreatedAt(), p.getId());
    }

    // ------------------------------------------------------------ authorize
    // noRollbackFor: a simulated decline is a business OUTCOME, not a
    // failed transaction — the FAILED status, the failed attempt, the
    // audit row and the completed idempotency result must COMMIT, and
    // only then does the caller see the 422 (audit LF-007: throwing
    // ApiException from a plain @Transactional rolled all of it back,
    // leaving the payment CREATED and re-authorizable). Every other
    // ApiException path in this method (forbidden, not found, claim
    // mismatch) is thrown before any mutation, so committing their
    // empty transaction changes nothing; invalid transitions throw
    // IllegalStateException and still roll back.
    @Transactional(noRollbackFor = ApiException.class)
    public CommandResult<PaymentResponse> authorize(UUID id, PaymentActionRequest req, String idempotencyKey) {
        // LF-013: authorisation is always for the full payment amount;
        // an amountPaise here was silently ignored. Reject it so a
        // client cannot believe it authorised a partial amount.
        if (req != null && req.amountPaise() != null) {
            throw ApiException.badRequest(
                "amountPaise is not accepted on authorize; authorisation is for the full payment amount");
        }
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.PAYMENTS_AUTHORIZE);
        String canonical = idempotencyService.canonicalHash(IdempotencyService.fields(
            "paymentId", id.toString(),
            "amountPaise", req == null ? null : req.amountPaise(),
            "simulateFailure", req != null && Boolean.TRUE.equals(req.simulateFailure())));
        String legacy = IdempotencyService.legacyHash("AUTHORIZE", id.toString(),
            req == null ? "" : String.valueOf(req.amountPaise()));
        var claim = idempotencyService.claim(idempotencyKey, id.toString(),
            "AUTHORIZE", canonical, legacy, PaymentResponse.class);
        if (claim.replayed()) return CommandResult.replayed(claim.body(), claim.httpStatus());
        idempotencyService.releaseOnRollback(idempotencyKey, id.toString(),
            "AUTHORIZE", canonical, legacy);

        Payment payment = lockOrThrow(id);
        scope.requireMerchantAccess(tenantId, payment.getMerchant().getId());
        payment.getStatus().checkTransitionTo(PaymentStatus.AUTHORIZED);
        if (req != null && Boolean.TRUE.equals(req.simulateFailure())) {
            recordAttempt(payment, AttemptType.AUTHORIZATION, AttemptStatus.FAILED,
                payment.getAmountPaise(), "Simulated processor declined the authorisation");
            payment.setStatus(PaymentStatus.FAILED);
            payment = paymentRepository.save(payment);
            // Complete the idempotency claim with the 422 outcome so a
            // same-key retry replays it instead of finding the key
            // stuck IN_PROGRESS; a fresh authorize hits the terminal
            // FAILED state and conflicts (409).
            idempotencyService.complete(idempotencyKey, id.toString(),
                "AUTHORIZE", canonical, legacy, toResponse(payment),
                HttpStatus.UNPROCESSABLE_ENTITY.value());
            auditService.logRich("PAYMENT_AUTHORIZATION_FAILED", "Payment", id.toString(),
                "Authorisation declined for " + Money.format(payment.getAmountPaise()),
                tenantId, "FAILED", "PROCESSOR_DECLINED", null);
            throw ApiException.unprocessable("Simulated processor declined the authorisation");
        }
        payment.setStatus(PaymentStatus.AUTHORIZED);
        payment.setAuthorizedAt(java.time.Instant.now(clock));
        payment = paymentRepository.save(payment);
        recordAttempt(payment, AttemptType.AUTHORIZATION, AttemptStatus.SUCCESS,
            payment.getAmountPaise(), null);
        PaymentResponse response = toResponse(payment);
        idempotencyService.complete(idempotencyKey, id.toString(),
            "AUTHORIZE", canonical, legacy, response, HttpStatus.OK.value());
        auditService.log("PAYMENT_AUTHORIZED", "Payment", id.toString(), "Authorised " + Money.format(payment.getAmountPaise()));
        return CommandResult.ok(response);
    }

    // ------------------------------------------------------------ capture
    @Transactional
    public CommandResult<PaymentResponse> capture(UUID id, PaymentActionRequest req, String idempotencyKey) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.PAYMENTS_CAPTURE);
        // LF-002: an explicitly sent non-positive amount is a client
        // error (400), never the internal -1 "amount omitted" sentinel.
        // Checked before the idempotency claim so the key is not spent
        // on a request that never executed. The DTO @Min(1) rejects it
        // at the API boundary; this guards direct service callers too.
        if (req != null && req.amountPaise() != null && req.amountPaise() < 1) {
            throw ApiException.badRequest("amountPaise must be positive when present");
        }
        long amount = req != null && req.amountPaise() != null ? req.amountPaise() : -1;
        String canonical = idempotencyService.canonicalHash(IdempotencyService.fields(
            "paymentId", id.toString(),
            "amountPaise", req == null ? null : req.amountPaise(),
            "simulateFailure", req != null && Boolean.TRUE.equals(req.simulateFailure())));
        String legacy = IdempotencyService.legacyHash("CAPTURE", id.toString(), String.valueOf(amount));
        var claim = idempotencyService.claim(idempotencyKey, id.toString(),
            "CAPTURE", canonical, legacy, PaymentResponse.class);
        if (claim.replayed()) return CommandResult.replayed(claim.body(), claim.httpStatus());
        idempotencyService.releaseOnRollback(idempotencyKey, id.toString(),
            "CAPTURE", canonical, legacy);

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
        payment.setCapturedAt(java.time.Instant.now(clock));
        payment = paymentRepository.save(payment);
        // Ledger posting happens in the same transaction: a posting failure
        // rolls back the status change too.
        ledgerService.postCapture(payment);
        recordAttempt(payment, AttemptType.CAPTURE, AttemptStatus.SUCCESS, captureAmount, null);
        outboxService.write("PAYMENT_CAPTURED", "Payment", payment.getId().toString(), Map.of(
            "paymentId", payment.getId().toString(),
            "merchantReference", payment.getMerchantReference(),
            "capturedPaise", captureAmount,
            "feePaise", payment.getFeePaise()));
        PaymentResponse response = toResponse(payment);
        idempotencyService.complete(idempotencyKey, id.toString(),
            "CAPTURE", canonical, legacy, response, HttpStatus.OK.value());
        auditService.log("PAYMENT_CAPTURED", "Payment", id.toString(),
            "Captured " + Money.format(captureAmount) + ", fee " + Money.format(payment.getFeePaise()));
        return CommandResult.ok(response);
    }

    // ------------------------------------------------------------ void
    @Transactional
    public CommandResult<PaymentResponse> voidPayment(UUID id, String idempotencyKey) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.PAYMENTS_VOID);
        String canonical = idempotencyService.canonicalHash(IdempotencyService.fields(
            "paymentId", id.toString()));
        String legacy = IdempotencyService.legacyHash("VOID", id.toString());
        var claim = idempotencyService.claim(idempotencyKey, id.toString(),
            "VOID", canonical, legacy, PaymentResponse.class);
        if (claim.replayed()) return CommandResult.replayed(claim.body(), claim.httpStatus());
        idempotencyService.releaseOnRollback(idempotencyKey, id.toString(),
            "VOID", canonical, legacy);

        Payment payment = lockOrThrow(id);
        scope.requireMerchantAccess(tenantId, payment.getMerchant().getId());
        payment.getStatus().checkTransitionTo(PaymentStatus.VOIDED);
        payment.setStatus(PaymentStatus.VOIDED);
        payment = paymentRepository.save(payment);
        recordAttempt(payment, AttemptType.VOID, AttemptStatus.SUCCESS, null, null);
        PaymentResponse response = toResponse(payment);
        idempotencyService.complete(idempotencyKey, id.toString(),
            "VOID", canonical, legacy, response, HttpStatus.OK.value());
        auditService.log("PAYMENT_VOIDED", "Payment", id.toString(), "Authorisation voided");
        return CommandResult.ok(response);
    }

    // ------------------------------------------------------------ refund
    @Transactional
    public CommandResult<PaymentResponse> refund(UUID id, PaymentActionRequest req, String idempotencyKey) {
        UUID tenantId = tenantId();
        authz.requireWrite(tenantId, Permissions.REFUNDS_REQUEST);
        // LF-002: an explicitly sent non-positive amount is a client
        // error (400), never the internal -1 "amount omitted" sentinel.
        // Checked before the idempotency claim so the key is not spent
        // on a request that never executed. The DTO @Min(1) rejects it
        // at the API boundary; this guards direct service callers too.
        if (req != null && req.amountPaise() != null && req.amountPaise() < 1) {
            throw ApiException.badRequest("amountPaise must be positive when present");
        }
        long amount = req != null && req.amountPaise() != null ? req.amountPaise() : -1;
        String canonical = idempotencyService.canonicalHash(IdempotencyService.fields(
            "paymentId", id.toString(),
            "amountPaise", req == null ? null : req.amountPaise(),
            "simulateFailure", req != null && Boolean.TRUE.equals(req.simulateFailure())));
        String legacy = IdempotencyService.legacyHash("REFUND", id.toString(), String.valueOf(amount));
        var claim = idempotencyService.claim(idempotencyKey, id.toString(),
            "REFUND", canonical, legacy, PaymentResponse.class);
        if (claim.replayed()) return CommandResult.replayed(claim.body(), claim.httpStatus());
        idempotencyService.releaseOnRollback(idempotencyKey, id.toString(),
            "REFUND", canonical, legacy);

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
            var pending = refundApprovalRepository
                .findByTenantIdAndPaymentIdAndAmountPaiseAndStatus(
                    tenantId, id, refundAmount, "PENDING");
            RefundApproval approval = pending.orElseGet(() ->
                recordRefundApproval(tenantId, payment, refundAmount, idempotencyKey));
            throw ApiException.accepted(
                "Refund of " + Money.format(refundAmount)
                    + " exceeds the approval threshold and needs an Operations Manager "
                    + "to approve it (approval " + approval.getId() + ")",
                java.util.Map.of("approvalId", approval.getId().toString(),
                    "approvalStatus", "PENDING"));
        }
        return executeRefundInternal(id, refundAmount, idempotencyKey,
            req != null && Boolean.TRUE.equals(req.simulateFailure()),
            new IdempotencyService.Hashes(canonical, legacy));
    }

    /**
     * Records an above-threshold refund approval in its own REQUIRES_NEW
     * transaction, together with its audit entry. This method's caller
     * answers 202 by throwing, which rolls the caller's transaction back;
     * recording here is what makes the approval (and its id) survive.
     * The client's idempotency key is stored on the approval so the
     * eventual execution can complete it (see AdjustmentService).
     */
    private RefundApproval recordRefundApproval(UUID tenantId, Payment payment,
                                                long refundAmount, String idempotencyKey) {
        return requiresNew.execute(status -> {
            var principal = TenantContextResolver.currentPrincipal();
            RefundApproval approval = new RefundApproval();
            approval.setTenantId(tenantId);
            approval.setPaymentId(payment.getId());
            approval.setMerchantId(payment.getMerchant().getId());
            approval.setAmountPaise(refundAmount);
            approval.setRequestedBy(principal == null ? new UUID(0L, 0L) : principal.getUserId());
            approval.setRequestedByEmail(principal == null ? "system" : principal.getUsername());
            approval.setIdempotencyKey(idempotencyKey);
            approval = refundApprovalRepository.save(approval);
            auditService.logRich("REFUND_APPROVAL_REQUESTED", "RefundApproval",
                approval.getId().toString(),
                "Refund of " + refundAmount + " paise exceeds the approval threshold; approval required",
                tenantId, "SUCCESS", null, null);
            return approval;
        });
    }

    /**
     * Executes a refund that has already passed the threshold / approval
     * checks. Called by {@link #refund} for below-threshold refunds and
     * by AdjustmentService after a manager approves a high-value refund.
     * The approval path claims the key itself; the direct path is called
     * with the claim already held by {@link #refund}.
     */
    @Transactional
    public CommandResult<PaymentResponse> executeRefund(UUID id, long refundAmount, String idempotencyKey,
                                                        boolean simulateFailure) {
        var hashes = idempotencyService.refundHashes(id, refundAmount, simulateFailure);
        var claim = idempotencyService.claim(idempotencyKey, id.toString(),
            "REFUND", hashes.canonical(), hashes.legacy(), PaymentResponse.class);
        if (claim.replayed()) return CommandResult.replayed(claim.body(), claim.httpStatus());
        idempotencyService.releaseOnRollback(idempotencyKey, id.toString(),
            "REFUND", hashes.canonical(), hashes.legacy());
        return executeRefundInternal(id, refundAmount, idempotencyKey, simulateFailure, hashes);
    }

    /**
     * The refund itself. Assumes the idempotency claim is already held
     * (by {@link #refund} or {@link #executeRefund}) and completes it
     * with the given hashes — the hashes of the request as the client
     * sent it, so a replay compares the same function.
     * Kept separate so the two entry points share one execution path and
     * one completion point.
     */
    private CommandResult<PaymentResponse> executeRefundInternal(UUID id, long refundAmount,
                                                                 String idempotencyKey,
                                                                 boolean simulateFailure,
                                                                 IdempotencyService.Hashes hashes) {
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
        // LF-006: cumulative-aware slice, so split refunds reverse
        // exactly feeRefundFor(total refunded) — the figure settlement
        // and netPayablePaise use — and payable reaches exactly 0.
        long feeRefund = Money.feeRefundForSlice(payment.getRefundedPaise(), refundAmount);
        payment.setRefundedPaise(payment.getRefundedPaise() + refundAmount);
        payment.setStatus(payment.getRefundedPaise() == payment.getCapturedPaise()
            ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED);
        payment = paymentRepository.save(payment);
        ledgerService.postRefund(payment, refundAmount, feeRefund);
        recordAttempt(payment, AttemptType.REFUND, AttemptStatus.SUCCESS, refundAmount, null);
        outboxService.write("PAYMENT_REFUNDED", "Payment", payment.getId().toString(), Map.of(
            "paymentId", payment.getId().toString(),
            "merchantReference", payment.getMerchantReference(),
            "refundPaise", refundAmount,
            "feeRefundPaise", feeRefund));
        PaymentResponse response = toResponse(payment);
        idempotencyService.complete(idempotencyKey, id.toString(),
            "REFUND", hashes.canonical(), hashes.legacy(), response, HttpStatus.OK.value());
        auditService.log("PAYMENT_REFUNDED", "Payment", id.toString(),
            "Refunded " + Money.format(refundAmount) + ", fee refund " + Money.format(feeRefund));
        return CommandResult.ok(response);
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
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }
}
