package com.ledgerflow.service;

import com.ledgerflow.domain.Money;
import com.ledgerflow.dto.Dtos.OverviewAggregatesResponse;
import com.ledgerflow.repository.JournalEntryRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.ReconciliationExceptionRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.repository.StatementImportRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.Permissions;
import com.ledgerflow.security.TenantContextResolver;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * Server-side overview aggregates : the numbers the
 * console overview shows, computed by aggregate queries over the
 * whole scope instead of by summing whichever page of payments the
 * browser happened to load. Five aggregate queries total (payments,
 * ledger balance, settlements, open exceptions, imports), no loaded
 * rows, no N+1. All money is integer paise.
 *
 * <p><b>Scope.</b> The caller's tenant, narrowed exactly as the
 * payments list narrows: a merchant-scoped caller (merchant viewer
 * or merchant-scoped API credential) is always restricted to their
 * assigned merchants, an explicit {@code merchantId} outside that
 * assignment is a 404 with no disclosure, and an empty assignment
 * yields all zeros. Without a merchantId an operator/auditor sees
 * the whole tenant; a merchant viewer sees their assigned merchants
 * combined. An explicit merchantId that does not exist in the tenant
 * yields zeros for an unscoped caller, matching the payments list
 * (which returns an empty page rather than a 404 there).
 *
 * <p><b>Definitions.</b>
 * <ul>
 *   <li>totalPayments / createdCount / authorizedCount / capturedCount /
 *       partiallyRefundedCount / refundedCount / voidedCount are
 *       CURRENT-state counts (a captured-then-refunded payment counts
 *       under refundedCount, not capturedCount). FAILED payments
 *       count only in totalPayments.</li>
 *   <li>readyToSettle: CAPTURED or PARTIALLY_REFUNDED with no
 *       settlement batch yet — settlement eligibility without a
 *       period cutoff. Its net payable sums
 *       {@code Payment.netPayablePaise()} over those payments:
 *       captured - fee - (refunded - feeRefund), where feeRefund is
 *       the 2% fee on the refunded total, rounded half-up per
 *       payment. Already-settled payments are excluded even though
 *       they are still CAPTURED.</li>
 *   <li>merchantPayableBalancePaise: the ledger Merchant Payable
 *       (account 2000) balance, credits minus debits, using the same
 *       SQL aggregate as the merchant ledger read (single-merchant
 *       scope calls it directly; a merchant set or the whole tenant
 *       uses its generalisation, so the tenant total is exactly the
 *       sum of the per-merchant balances). This is what the ledger
 *       says is owed, which falls to zero for a merchant once their
 *       batches settle; it is not a sum over payments.</li>
 *   <li>settlementsCount counts batches in every status;
 *       settlementsCompletedNetPaise sums netPayable over COMPLETED
 *       batches only (PENDING/PROCESSED/FAILED excluded; a COMPLETED
 *       batch whose payout later succeeded stays COMPLETED and stays
 *       counted — this is a historical batch total, not an
 *       outstanding amount).</li>
 *   <li>openExceptions counts OPEN reconciliation exceptions. When
 *       the scope is narrowed to merchants, only exceptions whose
 *       payment belongs to an in-scope merchant count; payment-less
 *       exceptions (unmatched statement rows) are not attributable
 *       to a merchant. Unscoped, every OPEN exception in the tenant
 *       counts.</li>
 *   <li>importsCount counts statement imports in the tenant.
 *       Imports carry no merchant, so a merchantId filter does not
 *       narrow it; a merchant-scoped caller receives 0 because they
 *       hold no reconciliation.read and tenant-level import activity
 *       is not theirs to see (same restriction as the import list
 *       and detail reads).</li>
 * </ul>
 */
@Service
public class OverviewService {

    private final PaymentRepository paymentRepository;
    private final JournalEntryRepository journalEntryRepository;
    private final SettlementBatchRepository settlementBatchRepository;
    private final ReconciliationExceptionRepository exceptionRepository;
    private final StatementImportRepository importRepository;
    private final TenantContextResolver resolver;
    private final AuthorizationService authz;
    private final MerchantScopeService scope;
    private final Clock clock;

    public OverviewService(PaymentRepository paymentRepository,
                           JournalEntryRepository journalEntryRepository,
                           SettlementBatchRepository settlementBatchRepository,
                           ReconciliationExceptionRepository exceptionRepository,
                           StatementImportRepository importRepository,
                           TenantContextResolver resolver,
                           AuthorizationService authz,
                           MerchantScopeService scope,
                           Clock clock) {
        this.paymentRepository = paymentRepository;
        this.journalEntryRepository = journalEntryRepository;
        this.settlementBatchRepository = settlementBatchRepository;
        this.exceptionRepository = exceptionRepository;
        this.importRepository = importRepository;
        this.resolver = resolver;
        this.authz = authz;
        this.scope = scope;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public OverviewAggregatesResponse aggregates(UUID merchantId) {
        UUID tenantId = resolver.resolveTenantId();
        authz.requirePermission(tenantId, Permissions.REPORTS_READ);
        Set<UUID> allowed = scope.assignedMerchantIds(tenantId);
        if (merchantId != null) scope.requireMerchantAccess(tenantId, merchantId);
        Instant asOf = Instant.now(clock);

        // Effective merchant scope: an explicit merchant wins; else a
        // merchant-scoped caller is narrowed to their assignment;
        // else the whole tenant (merchantIds null).
        Collection<UUID> merchantIds;
        if (merchantId != null) {
            merchantIds = Set.of(merchantId);
        } else if (allowed != null) {
            if (allowed.isEmpty()) {
                return zeros(asOf, merchantId);
            }
            merchantIds = allowed;
        } else {
            merchantIds = null;
        }
        boolean merchantScoped = merchantIds != null;
        // Never pass an empty IN list: unscoped queries carry one
        // dummy id behind a false/0 scope flag.
        Collection<UUID> queryIds = merchantScoped
            ? merchantIds : Set.of(new UUID(0L, 0L));

        Object[] payments = paymentRepository
            .aggregateCounts(tenantId, merchantScoped ? 1 : 0, queryIds).get(0);
        long payableBalance = merchantIds != null && merchantIds.size() == 1
            ? journalEntryRepository.merchantPayableBalance(
                tenantId, merchantIds.iterator().next())
            : journalEntryRepository.merchantPayableBalanceScoped(
                tenantId, merchantScoped ? 1 : 0, queryIds);
        Object[] settlements = settlementBatchRepository
            .aggregateCounts(tenantId, merchantScoped, queryIds).get(0);
        long openExceptions = exceptionRepository
            .countOpenScoped(tenantId, merchantScoped, queryIds);
        long importsCount = allowed != null
            ? 0L : importRepository.countByTenantId(tenantId);

        return new OverviewAggregatesResponse(
            asOf, Money.CURRENCY, merchantId,
            num(payments[0]), num(payments[1]), num(payments[2]),
            num(payments[3]), num(payments[4]), num(payments[5]),
            num(payments[6]), num(payments[7]), num(payments[8]),
            payableBalance,
            openExceptions,
            num(settlements[0]), num(settlements[1]),
            importsCount);
    }

    private static OverviewAggregatesResponse zeros(Instant asOf, UUID merchantId) {
        return new OverviewAggregatesResponse(asOf, Money.CURRENCY, merchantId,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** Native/JPQL aggregate columns arrive as Number subtypes. */
    private static long num(Object value) {
        return value == null ? 0L : ((Number) value).longValue();
    }
}
