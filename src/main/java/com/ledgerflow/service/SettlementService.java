package com.ledgerflow.service;

import com.ledgerflow.domain.Money;
import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.domain.SettlementBatch;
import com.ledgerflow.domain.SettlementCutoff;
import com.ledgerflow.domain.SettlementItem;
import com.ledgerflow.domain.SettlementStatus;
import com.ledgerflow.dto.Dtos.CreateSettlementRequest;
import com.ledgerflow.dto.Dtos.CursorPageResponse;
import com.ledgerflow.dto.Dtos.SettlementSummaryResponse;
import com.ledgerflow.dto.Dtos.SettlementItemResponse;
import com.ledgerflow.dto.Dtos.SettlementPreviewResponse;
import com.ledgerflow.dto.Dtos.SettlementResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.MerchantRepository;
import com.ledgerflow.repository.PayoutAttemptRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextResolver;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Deterministic settlement: same eligible input + same config = same result.
 * Eligibility: CAPTURED or PARTIALLY_REFUNDED, not already settled, captured
 * at or before the cutoff (period-end 23:59:59 Asia/Kolkata by default).
 * One batch per merchant per period (unique constraint), and one active
 * allocation per source payment (pessimistic lock on the eligible rows in
 * stable order + V6 uniqueness on settlement_items). The batch and its
 * ledger posting are created in one transaction.
 *
 * <p>Lock order (reliability §4, used consistently): tenant-scoped payment
 * rows, then the merchant aggregate row, then settlement rows. No other
 * service acquires these in the opposite order.
 */
@Service
public class SettlementService {

    private final SettlementBatchRepository batchRepository;
    private final PayoutAttemptRepository payoutAttemptRepository;
    private final PaymentRepository paymentRepository;
    private final MerchantRepository merchantRepository;
    private final MerchantService merchantService;
    private final LedgerService ledgerService;
    private final IdempotencyService idempotencyService;
    private final AuditService auditService;
    private final OutboxService outboxService;
    private final TenantContextResolver resolver;
    private final AuthorizationService authz;
    private final MerchantScopeService scope;

    public SettlementService(SettlementBatchRepository batchRepository,
                             PayoutAttemptRepository payoutAttemptRepository,
                             PaymentRepository paymentRepository,
                             MerchantRepository merchantRepository,
                             MerchantService merchantService,
                             LedgerService ledgerService,
                             IdempotencyService idempotencyService,
                             AuditService auditService,
                             OutboxService outboxService,
                             TenantContextResolver resolver,
                             AuthorizationService authz,
                             MerchantScopeService scope) {
        this.batchRepository = batchRepository;
        this.payoutAttemptRepository = payoutAttemptRepository;
        this.paymentRepository = paymentRepository;
        this.merchantRepository = merchantRepository;
        this.merchantService = merchantService;
        this.ledgerService = ledgerService;
        this.idempotencyService = idempotencyService;
        this.auditService = auditService;
        this.outboxService = outboxService;
        this.resolver = resolver;
        this.authz = authz;
        this.scope = scope;
    }

    /** Totals for a set of eligible payments, computed one way for preview and creation. */
    private record Totals(long gross, long fee, long refund, long net) {}

    private static Totals totalsFor(List<Payment> eligible) {
        long gross = 0, fee = 0, refund = 0, net = 0;
        for (Payment payment : eligible) {
            gross += payment.getCapturedPaise();
            fee += payment.getFeePaise();
            refund += payment.getRefundedPaise() - Money.feeRefundFor(payment.getRefundedPaise());
            net += payment.netPayablePaise();
        }
        return new Totals(gross, fee, refund, net);
    }

    private static SettlementItemResponse toItemResponse(Payment payment) {
        long refundNet = payment.getRefundedPaise() - Money.feeRefundFor(payment.getRefundedPaise());
        return new SettlementItemResponse(payment.getId(),
            payment.getMerchantReference(),
            payment.getCapturedPaise(), payment.getFeePaise(),
            refundNet, payment.netPayablePaise());
    }

    /**
     * Preview what a settlement WOULD contain: same eligibility, cutoff
     * and totals as creation, but nothing is created, locked or posted.
     * OPERATOR and AUDITOR may preview; a merchant viewer is scoped to
     * their own merchant by the scope check below.
     */
    @Transactional(readOnly = true)
    public SettlementPreviewResponse previewSettlement(CreateSettlementRequest req) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requirePermission(tenantId, Permissions.SETTLEMENTS_READ);
        scope.requireMerchantAccess(tenantId, req.merchantId());
        if (req.periodStart().isAfter(req.periodEnd())) {
            throw ApiException.badRequest("periodStart must be on or before periodEnd");
        }
        merchantService.getOrThrow(req.merchantId());
        SettlementCutoff.ResolvedCutoff cutoff = SettlementCutoff.resolve(req.periodEnd(), req.cutoffAt());
        List<Payment> eligible = paymentRepository.findEligibleForSettlement(
            tenantId, req.merchantId(), List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED),
            cutoff.instant());
        Totals totals = totalsFor(eligible);
        return new SettlementPreviewResponse(req.merchantId(), req.periodStart(), req.periodEnd(),
            cutoff.instant(), cutoff.timezone(), cutoff.policy(),
            totals.gross(), totals.fee(), totals.refund(), totals.net(),
            eligible.size(), eligible.stream().map(SettlementService::toItemResponse).toList());
    }

    @Transactional
    public CommandResult<SettlementResponse> createSettlement(CreateSettlementRequest req, String idempotencyKey) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requireWrite(tenantId, Permissions.SETTLEMENTS_CREATE);
        scope.requireMerchantAccess(tenantId, req.merchantId());
        if (req.periodStart().isAfter(req.periodEnd())) {
            throw ApiException.badRequest("periodStart must be on or before periodEnd");
        }
        SettlementCutoff.ResolvedCutoff resolvedCutoff =
            SettlementCutoff.resolve(req.periodEnd(), req.cutoffAt());
        String canonical = idempotencyService.canonicalHash(IdempotencyService.fields(
            "merchantId", req.merchantId().toString(),
            "periodStart", req.periodStart().toString(),
            "periodEnd", req.periodEnd().toString(),
            "cutoffAt", req.cutoffAt() == null ? null : req.cutoffAt().toString()));
        String legacy = IdempotencyService.legacyHash(req.merchantId().toString(),
            req.periodStart().toString(), req.periodEnd().toString());
        var claim = idempotencyService.claim(idempotencyKey, req.merchantId().toString(),
            "CREATE_SETTLEMENT", canonical, legacy, SettlementResponse.class);
        if (claim.replayed()) return CommandResult.replayed(claim.body(), claim.httpStatus());
        idempotencyService.releaseOnRollback(idempotencyKey, req.merchantId().toString(),
            "CREATE_SETTLEMENT", canonical, legacy);

        var merchant = merchantService.getOrThrow(req.merchantId());

        if (batchRepository.findByTenantIdAndMerchantIdAndPeriodStartAndPeriodEnd(
                tenantId, req.merchantId(), req.periodStart(), req.periodEnd()).isPresent()) {
            throw ApiException.conflict("A settlement batch already exists for this merchant and period");
        }

        // Lock the eligible payment rows in stable order (capturedAt asc,
        // id asc). A concurrent settlement with an overlapping period blocks
        // here; under READ COMMITTED it then re-reads each row, and a
        // payment the winner just settled no longer matches
        // "settlementBatch is null", so it is excluded from this batch.
        List<Payment> eligible = paymentRepository.findEligibleForSettlementForUpdate(
            tenantId, req.merchantId(), List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED),
            resolvedCutoff.instant());
        if (eligible.isEmpty()) {
            throw ApiException.badRequest("No eligible captured payments for this merchant and period");
        }
        // Merchant aggregate row, second in the lock order, before any
        // settlement row is inserted.
        merchantRepository.findByTenantIdAndIdForUpdate(tenantId, req.merchantId())
            .orElseThrow(() -> ApiException.notFound("Merchant " + req.merchantId()));

        SettlementBatch batch = new SettlementBatch();
        batch.setTenantId(tenantId);
        batch.setBatchRef("STL-" + req.periodStart() + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
        batch.setMerchant(merchant);
        batch.setPeriodStart(req.periodStart());
        batch.setPeriodEnd(req.periodEnd());
        batch.setCutoffAt(resolvedCutoff.instant());
        batch.setCutoffTimezone(resolvedCutoff.timezone());
        batch.setCutoffPolicy(resolvedCutoff.policy());
        batch.setStatus(SettlementStatus.PROCESSED);

        Totals totals = totalsFor(eligible);
        for (Payment payment : eligible) {
            SettlementItem item = new SettlementItem();
            item.setTenantId(tenantId);
            item.setBatch(batch);
            item.setPayment(payment);
            item.setGrossAmountPaise(payment.getCapturedPaise());
            item.setFeeAmountPaise(payment.getFeePaise());
            item.setRefundAmountPaise(payment.getRefundedPaise() - Money.feeRefundFor(payment.getRefundedPaise()));
            item.setNetPayablePaise(payment.netPayablePaise());
            batch.getItems().add(item);
        }
        batch.setGrossAmountPaise(totals.gross());
        batch.setFeeAmountPaise(totals.fee());
        batch.setRefundAmountPaise(totals.refund());
        batch.setNetPayablePaise(totals.net());
        batch.setItemCount(eligible.size());

        try {
            batch = batchRepository.save(batch);
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("A settlement batch already exists for this merchant and period");
        }
        // Mark payments settled and post the settlement journal entry,
        // all in the same transaction as the batch creation.
        for (Payment payment : eligible) {
            payment.setSettlementBatch(batch);
            paymentRepository.save(payment);
        }
        ledgerService.postSettlement(batch);
        batch.setStatus(SettlementStatus.COMPLETED);
        batch = batchRepository.save(batch);

        SettlementResponse response = toResponse(batch);
        idempotencyService.complete(idempotencyKey, req.merchantId().toString(),
            "CREATE_SETTLEMENT", canonical, legacy, response, HttpStatus.CREATED.value());
        outboxService.write("SETTLEMENT_CREATED", "SettlementBatch", batch.getId().toString(), Map.of(
            "settlementBatchId", batch.getId().toString(),
            "merchantId", req.merchantId().toString(),
            "netPayablePaise", totals.net(),
            "itemCount", eligible.size()));
        auditService.log("SETTLEMENT_CREATED", "SettlementBatch", batch.getId().toString(),
            "Batch " + batch.getBatchRef() + " net payable " + Money.format(totals.net())
                + " for " + eligible.size() + " payments");
        return CommandResult.created(response);
    }


    /**
     * settlement list, newest first
     * (createdAt desc, id desc), keyset-paged on (createdAt, id) like
     * the payments timeline. Merchant scoping follows the payments
     * list exactly: a merchant-scoped caller (merchant viewer or
     * merchant-scoped API credential) sees only assigned merchants
     * even with no merchantId filter, an empty assignment sees an
     * empty page, and asking for an unassigned merchant is a 404
     * with no disclosure. Payout state for the page comes from one
     * aggregate query, never one query per batch. Size is clamped
     * like the timeline (1..Pagination.MAX_PAGE_SIZE); an invalid
     * status or cursor is a 400 in the standard error shape.
     */
    @Transactional(readOnly = true)
    public CursorPageResponse<SettlementSummaryResponse> listSettlements(
            UUID merchantId, String status, String cursor, int size) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requirePermission(tenantId, Permissions.SETTLEMENTS_READ);
        SettlementStatus statusFilter = parseStatus(status);
        java.util.Set<UUID> allowed = scope.assignedMerchantIds(tenantId);
        if (merchantId != null) scope.requireMerchantAccess(tenantId, merchantId);
        int safeSize = Math.max(1, Math.min(size, com.ledgerflow.web.Pagination.MAX_PAGE_SIZE));
        if (allowed != null && allowed.isEmpty()) {
            return new CursorPageResponse<>(List.of(), safeSize, null);
        }
        boolean merchantScoped = merchantId != null || allowed != null;
        java.util.Collection<UUID> merchantIds = merchantId != null
            ? java.util.Set.of(merchantId)
            : allowed != null ? allowed : java.util.Set.of(new UUID(0L, 0L));
        org.springframework.data.domain.Pageable pageable =
            org.springframework.data.domain.PageRequest.of(0, safeSize);
        List<SettlementBatch> rows;
        if (cursor == null || cursor.isBlank()) {
            rows = batchRepository.findListFirst(
                tenantId, merchantScoped, merchantIds, statusFilter, pageable);
        } else {
            KeysetCursor.Position after = KeysetCursor.decode(cursor);
            rows = batchRepository.findListAfter(tenantId, merchantScoped, merchantIds,
                statusFilter, after.createdAt(), after.id(), pageable);
        }
        java.util.Map<UUID, Object[]> payoutByBatch = new java.util.HashMap<>();
        if (!rows.isEmpty()) {
            for (Object[] row : payoutAttemptRepository.latestPayoutSummary(
                    tenantId, rows.stream().map(SettlementBatch::getId).toList())) {
                payoutByBatch.put((UUID) row[0], row);
            }
        }
        List<SettlementSummaryResponse> content = rows.stream()
            .map(b -> toSummaryResponse(b, payoutByBatch.get(b.getId())))
            .toList();
        String nextCursor = rows.size() < safeSize ? null
            : KeysetCursor.encode(rows.get(rows.size() - 1).getCreatedAt(),
                                  rows.get(rows.size() - 1).getId());
        return new CursorPageResponse<>(content, safeSize, nextCursor);
    }

    /** Status filter: null/blank = all; anything else must name a
     *  SettlementStatus exactly, or it is a 400 (never a 500 from
     *  enum conversion, and never silently ignored). */
    private static SettlementStatus parseStatus(String status) {
        if (status == null || status.isBlank()) return null;
        try {
            return SettlementStatus.valueOf(status);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("Invalid settlement status: "
                + status.substring(0, Math.min(status.length(), 64)));
        }
    }

    private static SettlementSummaryResponse toSummaryResponse(
            SettlementBatch b, Object[] payoutRow) {
        return new SettlementSummaryResponse(
            b.getId(), b.getBatchRef(), b.getMerchant().getId(),
            b.getStatus().name(), b.getGrossAmountPaise(), b.getFeeAmountPaise(),
            b.getRefundAmountPaise(), b.getNetPayablePaise(), b.getItemCount(),
            b.getPeriodStart(), b.getPeriodEnd(), b.getCreatedAt(),
            payoutRow == null ? "NONE" : (String) payoutRow[1],
            payoutRow == null ? 0L : ((Number) payoutRow[2]).longValue());
    }

    @Transactional(readOnly = true)
    public SettlementResponse getSettlement(String idOrRef) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requirePermission(tenantId, Permissions.SETTLEMENTS_READ);
        SettlementBatch batch = resolveBatch(tenantId, idOrRef);
        scope.requireMerchantAccess(tenantId, batch.getMerchant().getId());
        return toResponse(batch);
    }

    /**
     * Bug 2: the console lookup accepts the human-readable batch
     * reference as well as the UUID — the UI never shows a full UUID,
     * so a UUID-only lookup was unusable. A UUID-shaped value is
     * looked up by id; anything else is looked up by batch reference
     * (unique per tenant). Unknown either way is a 404, never a 500:
     * the old {@code @PathVariable UUID} conversion failure fell into
     * the catch-all handler.
     */
    private SettlementBatch resolveBatch(UUID tenantId, String idOrRef) {
        try {
            UUID id = UUID.fromString(idOrRef);
            return batchRepository.findByTenantIdAndId(tenantId, id)
                .orElseThrow(() -> ApiException.notFound("Settlement batch " + idOrRef));
        } catch (IllegalArgumentException notAUuid) {
            return batchRepository.findByTenantIdAndBatchRef(tenantId, idOrRef)
                .orElseThrow(() -> ApiException.notFound("Settlement batch " + idOrRef));
        }
    }

    /** Phase 3: the items list is capped at 100 rows in the response;
     *  itemCount is still the true total. A settlement over thousands of
     *  payments must not serialize an unbounded list in one response. */
    public static final int MAX_SETTLEMENT_ITEMS_RETURNED = 100;

    public static SettlementResponse toResponse(SettlementBatch b) {
        return new SettlementResponse(
            b.getId(), b.getBatchRef(), b.getMerchant().getId(),
            b.getPeriodStart(), b.getPeriodEnd(), b.getStatus().name(),
            b.getGrossAmountPaise(), b.getFeeAmountPaise(),
            b.getRefundAmountPaise(), b.getNetPayablePaise(), b.getItemCount(),
            b.getItems().stream()
                .limit(MAX_SETTLEMENT_ITEMS_RETURNED)
                .map(i -> new SettlementItemResponse(i.getPayment().getId(),
                    i.getPayment().getMerchantReference(),
                    i.getGrossAmountPaise(), i.getFeeAmountPaise(),
                    i.getRefundAmountPaise(), i.getNetPayablePaise()))
                .toList(),
            b.getCutoffAt(), b.getCutoffTimezone(), b.getCutoffPolicy(),
            b.getCreatedAt());
    }
}
