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
import com.ledgerflow.repository.JournalEntryRepository;
import com.ledgerflow.repository.LedgerAccountRepository;
import com.ledgerflow.repository.PaymentRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    public LedgerService(JournalEntryRepository journalEntryRepository,
                         LedgerAccountRepository accountRepository,
                         PaymentRepository paymentRepository) {
        this.journalEntryRepository = journalEntryRepository;
        this.accountRepository = accountRepository;
        this.paymentRepository = paymentRepository;
    }

    public LedgerAccount account(String code) {
        return accountRepository.findByCode(code)
            .orElseThrow(() -> ApiException.notFound("Ledger account " + code));
    }

    private String nextEntryRef() {
        return "JE-" + LocalDate.now() + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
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
        if (!entry.isBalanced()) throw new IllegalStateException("Settlement entry unbalanced");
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
        if (!reversal.isBalanced()) throw new IllegalStateException("Reversal entry unbalanced");
        return journalEntryRepository.save(reversal);
    }

    /** Independent verification: every entry in the DB must balance. */
    @Transactional(readOnly = true)
    public List<String> findUnbalancedEntryRefs() {
        return journalEntryRepository.findUnbalancedEntryRefs();
    }

    /** Merchant payable balance (credits - debits on account 2000) for one merchant,
     *  derived only from that merchant's payments' journal entries. */
    @Transactional(readOnly = true)
    public MerchantLedgerResponse merchantLedger(UUID merchantId) {
        List<Payment> payments = paymentRepository
            .findByMerchantId(merchantId, PageRequest.of(0, 1000)).getContent();
        List<String> refs = payments.stream().map(p -> p.getId().toString()).toList();
        List<JournalEntry> entries = refs.isEmpty() ? List.of()
            : journalEntryRepository.findByBusinessRefInOrderByPostedAtAsc(refs);
        long balance = entries.stream()
            .flatMap(e -> e.getLines().stream())
            .filter(l -> LedgerAccount.MERCHANT_PAYABLE.equals(l.getAccount().getCode()))
            .mapToLong(l -> l.getCreditPaise() - l.getDebitPaise())
            .sum();
        return new MerchantLedgerResponse(merchantId, balance, Money.format(balance),
            entries.stream().map(this::toResponse).toList());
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
