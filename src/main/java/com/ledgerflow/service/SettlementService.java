package com.ledgerflow.service;

import com.ledgerflow.domain.Money;
import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.PaymentStatus;
import com.ledgerflow.domain.SettlementBatch;
import com.ledgerflow.domain.SettlementItem;
import com.ledgerflow.domain.SettlementStatus;
import com.ledgerflow.dto.Dtos.CreateSettlementRequest;
import com.ledgerflow.dto.Dtos.SettlementItemResponse;
import com.ledgerflow.dto.Dtos.SettlementResponse;
import com.ledgerflow.exception.ApiException;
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

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Deterministic settlement: same eligible input + same config = same result.
 * Eligibility: CAPTURED or PARTIALLY_REFUNDED, not already settled, captured
 * at or before the cutoff. One batch per merchant per period (unique constraint).
 * The batch and its ledger posting are created in one transaction.
 */
@Service
public class SettlementService {

    private final SettlementBatchRepository batchRepository;
    private final PaymentRepository paymentRepository;
    private final MerchantService merchantService;
    private final LedgerService ledgerService;
    private final IdempotencyService idempotencyService;
    private final AuditService auditService;
    private final TenantContextResolver resolver;
    private final AuthorizationService authz;
    private final MerchantScopeService scope;

    public SettlementService(SettlementBatchRepository batchRepository,
                             PaymentRepository paymentRepository,
                             MerchantService merchantService,
                             LedgerService ledgerService,
                             IdempotencyService idempotencyService,
                             AuditService auditService,
                             TenantContextResolver resolver,
                             AuthorizationService authz,
                             MerchantScopeService scope) {
        this.batchRepository = batchRepository;
        this.paymentRepository = paymentRepository;
        this.merchantService = merchantService;
        this.ledgerService = ledgerService;
        this.idempotencyService = idempotencyService;
        this.auditService = auditService;
        this.resolver = resolver;
        this.authz = authz;
        this.scope = scope;
    }

    @Transactional
    public SettlementResponse createSettlement(CreateSettlementRequest req, String idempotencyKey) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requireWrite(tenantId, Permissions.SETTLEMENTS_CREATE);
        scope.requireMerchantAccess(tenantId, req.merchantId());
        if (req.periodStart().isAfter(req.periodEnd())) {
            throw ApiException.badRequest("periodStart must be on or before periodEnd");
        }
        String body = req.merchantId() + "|" + req.periodStart() + "|" + req.periodEnd();
        String hash = IdempotencyService.sha256Hex(body);
        Optional<SettlementResponse> replay = idempotencyService.replay(
            idempotencyKey, req.merchantId().toString(), "CREATE_SETTLEMENT", hash, SettlementResponse.class);
        if (replay.isPresent()) return replay.get();

        var merchant = merchantService.getOrThrow(req.merchantId());
        Instant cutoff = req.cutoffAt() != null ? req.cutoffAt()
            : req.periodEnd().atTime(LocalTime.MAX).toInstant(ZoneOffset.UTC);

        if (batchRepository.findByTenantIdAndMerchantIdAndPeriodStartAndPeriodEnd(
                tenantId, req.merchantId(), req.periodStart(), req.periodEnd()).isPresent()) {
            throw ApiException.conflict("A settlement batch already exists for this merchant and period");
        }

        List<Payment> eligible = paymentRepository.findEligibleForSettlement(
            tenantId, req.merchantId(), List.of(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED), cutoff);
        if (eligible.isEmpty()) {
            throw ApiException.badRequest("No eligible captured payments for this merchant and period");
        }

        SettlementBatch batch = new SettlementBatch();
        batch.setTenantId(tenantId);
        batch.setBatchRef("STL-" + req.periodStart() + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
        batch.setMerchant(merchant);
        batch.setPeriodStart(req.periodStart());
        batch.setPeriodEnd(req.periodEnd());
        batch.setCutoffAt(cutoff);
        batch.setStatus(SettlementStatus.PROCESSED);

        long gross = 0, fee = 0, refund = 0, net = 0;
        for (Payment payment : eligible) {
            SettlementItem item = new SettlementItem();
            item.setTenantId(tenantId);
            item.setBatch(batch);
            item.setPayment(payment);
            item.setGrossAmountPaise(payment.getCapturedPaise());
            item.setFeeAmountPaise(payment.getFeePaise());
            long refundNet = payment.getRefundedPaise() - Money.feeRefundFor(payment.getRefundedPaise());
            item.setRefundAmountPaise(refundNet);
            item.setNetPayablePaise(payment.netPayablePaise());
            batch.getItems().add(item);
            gross += payment.getCapturedPaise();
            fee += payment.getFeePaise();
            refund += refundNet;
            net += payment.netPayablePaise();
        }
        batch.setGrossAmountPaise(gross);
        batch.setFeeAmountPaise(fee);
        batch.setRefundAmountPaise(refund);
        batch.setNetPayablePaise(net);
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
        try {
            idempotencyService.store(idempotencyKey, req.merchantId().toString(),
                "CREATE_SETTLEMENT", hash, response, HttpStatus.CREATED.value());
        } catch (DataIntegrityViolationException ignored) {
            // concurrent duplicate won; replay path handles the next call
        }
        auditService.log("SETTLEMENT_CREATED", "SettlementBatch", batch.getId().toString(),
            "Batch " + batch.getBatchRef() + " net payable " + Money.format(net)
                + " for " + eligible.size() + " payments");
        return response;
    }

    @Transactional(readOnly = true)
    public SettlementResponse getSettlement(UUID id) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requirePermission(tenantId, Permissions.SETTLEMENTS_READ);
        SettlementBatch batch = batchRepository.findByTenantIdAndId(tenantId, id)
            .orElseThrow(() -> ApiException.notFound("Settlement batch " + id));
        scope.requireMerchantAccess(tenantId, batch.getMerchant().getId());
        return toResponse(batch);
    }

    public static SettlementResponse toResponse(SettlementBatch b) {
        return new SettlementResponse(
            b.getId(), b.getBatchRef(), b.getMerchant().getId(),
            b.getPeriodStart(), b.getPeriodEnd(), b.getStatus().name(),
            b.getGrossAmountPaise(), b.getFeeAmountPaise(),
            b.getRefundAmountPaise(), b.getNetPayablePaise(), b.getItemCount(),
            b.getItems().stream()
                .map(i -> new SettlementItemResponse(i.getPayment().getId(),
                    i.getPayment().getMerchantReference(),
                    i.getGrossAmountPaise(), i.getFeeAmountPaise(),
                    i.getRefundAmountPaise(), i.getNetPayablePaise()))
                .toList(),
            b.getCreatedAt());
    }
}
