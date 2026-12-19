package com.ledgerflow.service;

import com.ledgerflow.domain.PayoutAttempt;
import com.ledgerflow.domain.SettlementBatch;
import com.ledgerflow.domain.SettlementStatus;
import com.ledgerflow.dto.Dtos.PayoutAttemptResponse;
import com.ledgerflow.dto.Dtos.PayoutRequest;
import com.ledgerflow.dto.Dtos.SettlementResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.PayoutAttemptRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextResolver;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Simulated payout lifecycle (roadmap M4). There is no real bank payout
 * in v1: the attempt is simulated, mirroring the existing
 * {@code simulateFailure} pattern on payment commands.
 *
 * <ul>
 *   <li>Every attempt is a preserved row with an attempt number; a failed
 *       attempt can be retried by creating a new one.</li>
 *   <li>On success the payout ledger posting (Dr Settlement Clearing /
 *       Cr Processor Receivable) is made in the SAME transaction as the
 *       SUCCEEDED attempt, and at most one SUCCEEDED attempt can exist
 *       per batch (service check + partial unique index in V6), so the
 *       posting is made exactly once.</li>
 *   <li>When a payout is abandoned after failed attempts the batch moves
 *       to SettlementStatus.FAILED. FAILED is terminal: no further payout
 *       attempts are accepted for that batch, and the clearing balance
 *       remains owed until a future (out-of-scope) recovery flow.</li>
 *   <li>A batch must be COMPLETED (settled) before any payout attempt;
 *       PENDING/PROCESSED batches and FAILED batches both reject with 409.</li>
 * </ul>
 */
@Service
public class PayoutService {

    private final SettlementBatchRepository batchRepository;
    private final PayoutAttemptRepository attemptRepository;
    private final LedgerService ledgerService;
    private final IdempotencyService idempotencyService;
    private final AuditService auditService;
    private final TenantContextResolver resolver;
    private final AuthorizationService authz;
    private final MerchantScopeService scope;

    public PayoutService(SettlementBatchRepository batchRepository,
                         PayoutAttemptRepository attemptRepository,
                         LedgerService ledgerService,
                         IdempotencyService idempotencyService,
                         AuditService auditService,
                         TenantContextResolver resolver,
                         AuthorizationService authz,
                         MerchantScopeService scope) {
        this.batchRepository = batchRepository;
        this.attemptRepository = attemptRepository;
        this.ledgerService = ledgerService;
        this.idempotencyService = idempotencyService;
        this.auditService = auditService;
        this.resolver = resolver;
        this.authz = authz;
        this.scope = scope;
    }

    /**
     * Create (and execute, simulated) a payout attempt. The attempt row
     * itself is the resource, so a created attempt returns 201 whether
     * it SUCCEEDED or FAILED; the outcome is in its status. Idempotent
     * on (tenant, batch, key): replay returns the stored attempt.
     */
    @Transactional
    public CommandResult<PayoutAttemptResponse> createPayoutAttempt(
            UUID batchId, PayoutRequest req, String idempotencyKey) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requireWrite(tenantId, Permissions.SETTLEMENTS_PROCESS);
        boolean simulateFailure = req != null && Boolean.TRUE.equals(req.simulateFailure());
        String canonical = idempotencyService.canonicalHash(IdempotencyService.fields(
            "settlementBatchId", batchId.toString(),
            "simulateFailure", simulateFailure));
        // No v1 legacy hash exists for payouts (the operation is new in
        // Phase 2); the legacy slot carries the canonical hash, which is
        // only ever compared against hash_version 1 rows — of which there
        // can be none for CREATE_PAYOUT.
        var claim = idempotencyService.claim(idempotencyKey, batchId.toString(),
            "CREATE_PAYOUT", canonical, canonical, PayoutAttemptResponse.class);
        if (claim.replayed()) return CommandResult.replayed(claim.body(), claim.httpStatus());
        idempotencyService.releaseOnRollback(idempotencyKey, batchId.toString(),
            "CREATE_PAYOUT", canonical, canonical);

        // Lock the batch: attempts on one batch serialise, so the
        // at-most-one-success check and the attempt numbering cannot race.
        SettlementBatch batch = batchRepository.findByTenantIdAndIdForUpdate(tenantId, batchId)
            .orElseThrow(() -> ApiException.notFound("Settlement batch " + batchId));
        scope.requireMerchantAccess(tenantId, batch.getMerchant().getId());
        if (batch.getStatus() == SettlementStatus.FAILED) {
            throw ApiException.conflict("Payout was abandoned for this batch (status FAILED); no further attempts are accepted");
        }
        if (batch.getStatus() != SettlementStatus.COMPLETED) {
            throw ApiException.conflict("Settlement batch must be COMPLETED before a payout attempt (status " + batch.getStatus() + ")");
        }
        if (attemptRepository.findByTenantIdAndSettlementBatchIdAndStatus(
                tenantId, batchId, "SUCCEEDED").isPresent()) {
            throw ApiException.conflict("This batch already has a successful payout attempt; the payout posting was made exactly once");
        }

        PayoutAttempt attempt = new PayoutAttempt();
        attempt.setTenantId(tenantId);
        attempt.setSettlementBatch(batch);
        attempt.setAttemptNumber((int) attemptRepository.countByTenantIdAndSettlementBatchId(tenantId, batchId) + 1);
        attempt.setAmountPaise(batch.getNetPayablePaise());
        if (simulateFailure) {
            attempt.setStatus("FAILED");
            attempt.setFailureReason("Simulated payout failure");
            attempt = attemptRepository.save(attempt);
            auditService.log("PAYOUT_ATTEMPT_FAILED", "PayoutAttempt", attempt.getId().toString(),
                "Payout attempt " + attempt.getAttemptNumber() + " for batch " + batch.getBatchRef()
                    + " failed (simulated)");
        } else {
            attempt.setStatus("SUCCEEDED");
            attempt = attemptRepository.save(attempt);
            // Exactly once: this posting and the SUCCEEDED row commit or
            // roll back together; a second success is rejected above and
            // by the partial unique index in V6.
            ledgerService.postPayout(batch);
            auditService.log("PAYOUT_SUCCEEDED", "PayoutAttempt", attempt.getId().toString(),
                "Payout attempt " + attempt.getAttemptNumber() + " for batch " + batch.getBatchRef()
                    + " succeeded, " + com.ledgerflow.domain.Money.format(batch.getNetPayablePaise()));
        }
        PayoutAttemptResponse response = toResponse(attempt);
        idempotencyService.complete(idempotencyKey, batchId.toString(),
            "CREATE_PAYOUT", canonical, canonical, response, HttpStatus.CREATED.value());
        return CommandResult.created(response);
    }

    @Transactional(readOnly = true)
    public List<PayoutAttemptResponse> listPayoutAttempts(UUID batchId) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requirePermission(tenantId, Permissions.SETTLEMENTS_READ);
        SettlementBatch batch = batchRepository.findByTenantIdAndId(tenantId, batchId)
            .orElseThrow(() -> ApiException.notFound("Settlement batch " + batchId));
        scope.requireMerchantAccess(tenantId, batch.getMerchant().getId());
        return attemptRepository.findByTenantIdAndSettlementBatchIdOrderByAttemptNumberAsc(tenantId, batchId)
            .stream().map(PayoutService::toResponse).toList();
    }

    /**
     * Abandon the payout for a batch after failed attempts. Requires at
     * least one FAILED attempt and no SUCCEEDED attempt. The batch moves
     * to FAILED, which is terminal. There is no un-abandon: recovery is
     * a future adjustment flow, not a status flip.
     */
    @Transactional
    public SettlementResponse abandonPayout(UUID batchId) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requireWrite(tenantId, Permissions.SETTLEMENTS_CANCEL);
        SettlementBatch batch = batchRepository.findByTenantIdAndIdForUpdate(tenantId, batchId)
            .orElseThrow(() -> ApiException.notFound("Settlement batch " + batchId));
        scope.requireMerchantAccess(tenantId, batch.getMerchant().getId());
        if (batch.getStatus() == SettlementStatus.FAILED) {
            throw ApiException.conflict("Payout was already abandoned for this batch");
        }
        if (batch.getStatus() != SettlementStatus.COMPLETED) {
            throw ApiException.conflict("Only a COMPLETED batch's payout can be abandoned (status " + batch.getStatus() + ")");
        }
        if (attemptRepository.findByTenantIdAndSettlementBatchIdAndStatus(
                tenantId, batchId, "SUCCEEDED").isPresent()) {
            throw ApiException.conflict("This batch already has a successful payout; it cannot be abandoned");
        }
        List<PayoutAttempt> attempts = attemptRepository
            .findByTenantIdAndSettlementBatchIdOrderByAttemptNumberAsc(tenantId, batchId);
        if (attempts.stream().noneMatch(a -> "FAILED".equals(a.getStatus()))) {
            throw ApiException.conflict("Payout can only be abandoned after at least one failed attempt");
        }
        batch.setStatus(SettlementStatus.FAILED);
        batch = batchRepository.save(batch);
        auditService.log("PAYOUT_ABANDONED", "SettlementBatch", batch.getId().toString(),
            "Payout abandoned for batch " + batch.getBatchRef() + " after "
                + attempts.size() + " attempt(s)");
        return SettlementService.toResponse(batch);
    }

    public static PayoutAttemptResponse toResponse(PayoutAttempt a) {
        return new PayoutAttemptResponse(
            a.getId(), a.getSettlementBatch().getId(), a.getAttemptNumber(),
            a.getStatus(), a.getAmountPaise(), a.getFailureReason(), a.getCreatedAt());
    }
}
