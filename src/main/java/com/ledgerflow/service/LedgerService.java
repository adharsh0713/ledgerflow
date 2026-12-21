package com.ledgerflow.service;

import com.ledgerflow.domain.JournalEntry;
import com.ledgerflow.domain.JournalEntryLine;
import com.ledgerflow.domain.LedgerAccount;
import com.ledgerflow.domain.Money;
import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.SettlementBatch;
import com.ledgerflow.dto.Dtos.JournalEntryResponse;
import com.ledgerflow.dto.Dtos.LedgerLineResponse;
import com.ledgerflow.dto.Dtos.MerchantLedgerResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.domain.FinancialAdjustment;
import com.ledgerflow.repository.JournalEntryRepository;
import com.ledgerflow.repository.LedgerAccountRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.TenantContextHolder;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The heart of LedgerFlow. Every financial effect is a balanced journal
 * entry posted inside the same DB transaction as the business change, so
 * a failure half-way rolls the whole thing back. See docs/LEDGER_DESIGN.md
 * and docs/ACCOUNTING_POLICY.md.
 */
@Service
public class LedgerService {

    private final JournalEntryRepository journalEntryRepository;
    private final LedgerAccountRepository accountRepository;
    private final PaymentRepository paymentRepository;
    private final SettlementBatchRepository settlementBatchRepository;
    private final MerchantScopeService merchantScopeService;
    private final Clock clock;

    public LedgerService(JournalEntryRepository journalEntryRepository,
                         LedgerAccountRepository accountRepository,
                         PaymentRepository paymentRepository,
                         SettlementBatchRepository settlementBatchRepository,
                         MerchantScopeService merchantScopeService,
                         Clock clock) {
        this.journalEntryRepository = journalEntryRepository;
        this.accountRepository = accountRepository;
        this.paymentRepository = paymentRepository;
        this.settlementBatchRepository = settlementBatchRepository;
        this.merchantScopeService = merchantScopeService;
        this.clock = clock;
    }

    /** Chart of accounts is per tenant (V4). */
    public LedgerAccount account(String code) {
        return accountRepository.findByTenantIdAndCode(TenantContextHolder.get(), code)
            .orElseThrow(() -> ApiException.notFound("Ledger account " + code));
    }

    private void stampTenant(JournalEntry entry) {
        entry.setTenantId(TenantContextHolder.get());
        entry.getLines().forEach(l -> l.setTenantId(TenantContextHolder.get()));
    }

    private String nextEntryRef() {
        return "JE-" + LocalDate.now(clock) + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private JournalEntryLine line(JournalEntry entry, LedgerAccount account,
                                  long debit, long credit, String description) {
        if (debit < 0 || credit < 0) throw new IllegalArgumentException("amounts must be >= 0");
        if (debit > 0 && credit > 0) throw new IllegalArgumentException("a line is a debit OR a credit, not both");
        JournalEntryLine l = new JournalEntryLine();
        l.setEntry(entry);
        l.setAccount(account);
        l.setDebitPaise(debit);
        l.setCreditPaise(credit);
        l.setDescription(description);
        return l;
    }

    /** Validates balance, then persists. The balance check is the core invariant:
     *  sum(debits) == sum(credits) for every entry, in one currency (INR). */
    @Transactional
    public JournalEntry post(String businessType, String businessRef, String description,
                             List<JournalEntryLine> lines) {
        JournalEntry entry = new JournalEntry();
        entry.setEntryRef(nextEntryRef());
        entry.setBusinessType(businessType);
        entry.setBusinessRef(businessRef);
        entry.setDescription(description);
        lines.forEach(l -> l.setEntry(entry));
        entry.setLines(lines);
        stampTenant(entry);
        if (!entry.isBalanced()) {
            throw new IllegalStateException("Refusing to post unbalanced journal entry: debits "
                + entry.totalDebits() + " != credits " + entry.totalCredits());
        }
        return journalEntryRepository.save(entry);
    }

    /** Capture of Rs X (fee 2%): Dr Processor Receivable X / Cr Merchant Payable (X - fee) / Cr Fee Revenue fee. */
    @Transactional
    public JournalEntry postCapture(Payment payment) {
        long captured = payment.getCapturedPaise();
        long fee = payment.getFeePaise();
        long net = captured - fee;
        LedgerAccount receivable = account(LedgerAccount.PROCESSOR_RECEIVABLE);
        LedgerAccount payable = account(LedgerAccount.MERCHANT_PAYABLE);
        LedgerAccount feeRevenue = account(LedgerAccount.FEE_REVENUE);
        JournalEntry entry = new JournalEntry();
        entry.setEntryRef(nextEntryRef());
        entry.setBusinessType("PAYMENT");
        entry.setBusinessRef(payment.getId().toString());
        entry.setDescription("Capture of " + payment.getMerchantReference() + " (" + Money.format(captured) + ")");
        entry.setLines(List.of(
            line(entry, receivable, captured, 0, "Processor receivable"),
            line(entry, payable, 0, net, "Merchant payable"),
            line(entry, feeRevenue, 0, fee, "Fee revenue 2%")));
        stampTenant(entry);
        if (!entry.isBalanced()) throw new IllegalStateException("Capture entry unbalanced");
        return journalEntryRepository.save(entry);
    }

    /** Refund of Rs R (fee refund 2% of R): Dr Merchant Payable (R - feeRefund) / Dr Fee Revenue feeRefund / Cr Processor Receivable R. */
    @Transactional
    public JournalEntry postRefund(Payment payment, long refundPaise, long feeRefundPaise) {
        long netRefund = refundPaise - feeRefundPaise;
        LedgerAccount receivable = account(LedgerAccount.PROCESSOR_RECEIVABLE);
        LedgerAccount payable = account(LedgerAccount.MERCHANT_PAYABLE);
        LedgerAccount feeRevenue = account(LedgerAccount.FEE_REVENUE);
        JournalEntry entry = new JournalEntry();
        entry.setEntryRef(nextEntryRef());
        entry.setBusinessType("PAYMENT");
        entry.setBusinessRef(payment.getId().toString());
        entry.setDescription("Refund of " + payment.getMerchantReference() + " (" + Money.format(refundPaise) + ")");
        List<JournalEntryLine> lines = new java.util.ArrayList<>();
        lines.add(line(entry, payable, netRefund, 0, "Merchant payable reduced"));
        if (feeRefundPaise > 0) {
            lines.add(line(entry, feeRevenue, feeRefundPaise, 0, "Fee revenue reversed"));
        }
        lines.add(line(entry, receivable, 0, refundPaise, "Processor receivable reduced"));
        entry.setLines(lines);
        stampTenant(entry);
        if (!entry.isBalanced()) throw new IllegalStateException("Refund entry unbalanced");
        return journalEntryRepository.save(entry);
    }

    /** Settlement: Dr Merchant Payable net / Cr Settlement Clearing net. */
    @Transactional
    public JournalEntry postSettlement(SettlementBatch batch) {
        LedgerAccount payable = account(LedgerAccount.MERCHANT_PAYABLE);
        LedgerAccount clearing = account(LedgerAccount.SETTLEMENT_CLEARING);
        JournalEntry entry = new JournalEntry();
        entry.setEntryRef(nextEntryRef());
        entry.setBusinessType("SETTLEMENT");
        entry.setBusinessRef(batch.getId().toString());
        entry.setDescription("Settlement " + batch.getBatchRef() + " (" + Money.format(batch.getNetPayablePaise()) + ")");
        entry.setLines(List.of(
            line(entry, payable, batch.getNetPayablePaise(), 0, "Merchant payable settled"),
            line(entry, clearing, 0, batch.getNetPayablePaise(), "Settlement clearing")));
        stampTenant(entry);
        if (!entry.isBalanced()) throw new IllegalStateException("Settlement entry unbalanced");
        return journalEntryRepository.save(entry);
    }

    /** Payout (simulated, roadmap M4): Dr Settlement Clearing net /
     *  Cr Processor Receivable net — the processor pays the settled
     *  amount out of what it collected. Called in the same transaction
     *  as the SUCCEEDED payout attempt, so the posting is made exactly
     *  once: a second success for the same batch is rejected before it
     *  can post (service check + partial unique index in V6). */
    @Transactional
    public JournalEntry postPayout(SettlementBatch batch) {
        LedgerAccount clearing = account(LedgerAccount.SETTLEMENT_CLEARING);
        LedgerAccount receivable = account(LedgerAccount.PROCESSOR_RECEIVABLE);
        JournalEntry entry = new JournalEntry();
        entry.setEntryRef(nextEntryRef());
        entry.setBusinessType("PAYOUT");
        entry.setBusinessRef(batch.getId().toString());
        entry.setDescription("Payout " + batch.getBatchRef() + " (" + Money.format(batch.getNetPayablePaise()) + ")");
        entry.setLines(List.of(
            line(entry, clearing, batch.getNetPayablePaise(), 0, "Settlement clearing paid out"),
            line(entry, receivable, 0, batch.getNetPayablePaise(), "Processor receivable reduced")));
        stampTenant(entry);
        if (!entry.isBalanced()) throw new IllegalStateException("Payout entry unbalanced");
        return journalEntryRepository.save(entry);
    }

    /** Correction: a reversing entry with swapped debits/credits. The original
     *  entry is never edited or deleted. */
    @Transactional
    public JournalEntry postReversal(JournalEntry original, String reason) {
        JournalEntry reversal = new JournalEntry();
        reversal.setEntryRef(nextEntryRef());
        reversal.setBusinessType("REVERSAL");
        reversal.setBusinessRef(original.getBusinessRef());
        reversal.setDescription("Reversal of " + original.getEntryRef() + ": " + reason);
        List<JournalEntryLine> lines = original.getLines().stream()
            .map(l -> line(reversal, l.getAccount(), l.getCreditPaise(), l.getDebitPaise(),
                           "Reversal: " + l.getDescription()))
            .toList();
        reversal.setLines(lines);
        stampTenant(reversal);
        if (!reversal.isBalanced()) throw new IllegalStateException("Reversal entry unbalanced");
        return journalEntryRepository.save(reversal);
    }

    /**
     * Approved manual adjustment (SAAS §5.5): a new balanced entry, never
     * an edit. CREDIT_MERCHANT increases what the merchant is owed
     * (Dr Processor Receivable / Cr Merchant Payable); DEBIT_MERCHANT is
     * the reverse. The entry carries the adjustment's tenant.
     */
    @Transactional
    public JournalEntry postAdjustment(FinancialAdjustment adjustment) {
        LedgerAccount receivable = account(LedgerAccount.PROCESSOR_RECEIVABLE);
        LedgerAccount payable = account(LedgerAccount.MERCHANT_PAYABLE);
        JournalEntry entry = new JournalEntry();
        entry.setEntryRef(nextEntryRef());
        entry.setBusinessType("ADJUSTMENT");
        entry.setBusinessRef(adjustment.getId().toString());
        entry.setDescription("Adjustment: " + adjustment.getReason());
        long amount = adjustment.getAmountPaise();
        if ("CREDIT_MERCHANT".equals(adjustment.getDirection())) {
            entry.setLines(List.of(
                line(entry, receivable, amount, 0, "Processor receivable"),
                line(entry, payable, 0, amount, "Merchant payable increased")));
        } else {
            entry.setLines(List.of(
                line(entry, payable, amount, 0, "Merchant payable reduced"),
                line(entry, receivable, 0, amount, "Processor receivable reduced")));
        }
        stampTenant(entry);
        if (!entry.isBalanced()) throw new IllegalStateException("Adjustment entry unbalanced");
        return journalEntryRepository.save(entry);
    }

    /** Independent verification: every entry in the DB must balance. */
    @Transactional(readOnly = true)
    public List<String> findUnbalancedEntryRefs() {
        return journalEntryRepository.findUnbalancedEntryRefs();
    }

    /**
     * Merchant payable balance (credits - debits on account 2000) for one merchant.
     *
     * <p>Phase 3: the balance is a single SQL aggregate
     * ({@code JournalEntryRepository.merchantPayableBalance}), not the sum
     * of loaded entries. The old code loaded up to 1,000 payments' entries
     * plus all their lines into the heap (one lazy load per entry, one per
     * line's account) and summed in Java — and silently truncated the
     * balance to the first 1,000 payments (measured on the seeded dataset:
     * the old code reported Rs 236,099.25 for a merchant whose true payable
     * is Rs 3,995,962.99). Entries are now paged separately
     * ({@link #merchantLedger(UUID, int, int)}), so the balance is correct
     * at any merchant size and the entries list is bounded.
     */
    @Transactional(readOnly = true)
    public MerchantLedgerResponse merchantLedger(UUID merchantId) {
        return merchantLedger(merchantId, 0, 100);
    }

    /** Paged merchant ledger: aggregate balance + one page of entries. */
    @Transactional(readOnly = true)
    public MerchantLedgerResponse merchantLedger(UUID merchantId, int page, int size) {
        java.util.UUID tenantId = TenantContextHolder.get();
        merchantScopeService.requireMerchantAccess(tenantId, merchantId);
        long balance = journalEntryRepository.merchantPayableBalance(tenantId, merchantId);
        var entriesPage = journalEntryRepository.findMerchantEntries(
            tenantId, merchantId,
            // Unsorted: the native query already orders by posted_at, id.
            // Passing Sort.by("postedAt") made Spring Data append
            // "order by e.postedAt" to the native SQL, which Postgres
            // rejects (the column is posted_at). Caught by the live
            // after-measurement, not by the mocked unit test.
            com.ledgerflow.web.Pagination.of(page, size));
        return new MerchantLedgerResponse(merchantId, balance, Money.format(balance),
            entriesPage.getContent().stream().map(this::toResponse).toList(),
            entriesPage.getTotalElements());
    }

    public JournalEntryResponse toResponse(JournalEntry entry) {
        return new JournalEntryResponse(
            entry.getEntryRef(), entry.getBusinessType(), entry.getBusinessRef(),
            entry.getCurrency(), entry.getStatus(), entry.getPostedAt(),
            entry.getDescription(),
            entry.getLines().stream()
                .map(l -> new LedgerLineResponse(l.getAccount().getCode(), l.getAccount().getName(),
                    l.getDebitPaise(), l.getCreditPaise(), l.getDescription()))
                .toList(),
            entry.totalDebits(), entry.totalCredits());
    }
}
