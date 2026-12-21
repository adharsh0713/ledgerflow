package com.ledgerflow.service;

import com.ledgerflow.domain.JournalEntry;
import com.ledgerflow.domain.JournalEntryLine;
import com.ledgerflow.domain.LedgerAccount;
import com.ledgerflow.domain.Payment;
import com.ledgerflow.domain.SettlementBatch;
import com.ledgerflow.dto.Dtos.MerchantLedgerResponse;
import com.ledgerflow.repository.JournalEntryRepository;
import com.ledgerflow.repository.LedgerAccountRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression test for a merchant-ledger bug found by live verification
 * (2026-12-06): merchantLedger only looked up journal entries keyed by
 * payment ids, so settlement and payout entries (keyed by batch id) were
 * invisible and the payable balance stayed at the pre-settlement figure
 * after a settlement. A ₹500 capture + settlement + payout must show all
 * three entries and a payable balance of zero.
 */
class LedgerServiceTest {

    private final UUID tenantId = UUID.randomUUID();
    private final UUID merchantId = UUID.randomUUID();
    private final UUID paymentId = UUID.randomUUID();
    private final UUID batchId = UUID.randomUUID();

    @BeforeEach
    void setTenant() {
        TenantContextHolder.set(tenantId);
    }

    @AfterEach
    void clearTenant() {
        TenantContextHolder.clear();
    }

    private static LedgerAccount account(String code) {
        LedgerAccount a = new LedgerAccount();
        a.setCode(code);
        a.setName(code);
        return a;
    }

    private static JournalEntryLine line(JournalEntry entry, String code, long debit, long credit) {
        JournalEntryLine l = new JournalEntryLine();
        l.setEntry(entry);
        l.setAccount(account(code));
        l.setDebitPaise(debit);
        l.setCreditPaise(credit);
        return l;
    }

    private static JournalEntry entry(String ref, String type, String businessRef, JournalEntryLine... lines) {
        JournalEntry e = new JournalEntry();
        e.setEntryRef(ref);
        e.setBusinessType(type);
        e.setBusinessRef(businessRef);
        e.setLines(List.of(lines));
        for (JournalEntryLine l : lines) {
            l.setEntry(e);
        }
        return e;
    }

    @Test
    void merchantLedgerIncludesSettlementAndPayoutEntriesAndZeroPayable() {
        Payment payment = new Payment();
        payment.setId(paymentId);
        SettlementBatch batch = new SettlementBatch();
        batch.setId(batchId);

        JournalEntry capture = entry("JE-1", "PAYMENT", paymentId.toString(),
            line(null, "1000", 50000, 0),
            line(null, "2000", 0, 49000),
            line(null, "3000", 0, 1000));
        JournalEntry settlement = entry("JE-2", "SETTLEMENT", batchId.toString(),
            line(null, "2000", 49000, 0),
            line(null, "4000", 0, 49000));
        JournalEntry payout = entry("JE-3", "PAYOUT", batchId.toString(),
            line(null, "4000", 49000, 0),
            line(null, "1000", 0, 49000));

        JournalEntryRepository journalRepo = mock(JournalEntryRepository.class);
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        SettlementBatchRepository batchRepo = mock(SettlementBatchRepository.class);
        // Phase 3: the balance is the SQL aggregate and the entries are one
        // page from findMerchantEntries (which covers payment-keyed AND
        // batch-keyed entries in SQL). The old test asserted the Java refs
        // list contained the batch id; that list no longer exists — the
        // equivalent assertion is that the page contains JE-2/JE-3 and the
        // aggregate balance is zero.
        when(journalRepo.merchantPayableBalance(tenantId, merchantId)).thenReturn(0L);
        when(journalRepo.findMerchantEntries(eq(tenantId), eq(merchantId), any()))
            .thenReturn(new PageImpl<>(List.of(capture, settlement, payout), PageRequest.of(0, 100), 3));

        LedgerService service = new LedgerService(
            journalRepo,
            mock(LedgerAccountRepository.class),
            paymentRepo,
            batchRepo,
            mock(MerchantScopeService.class),
            Clock.fixed(java.time.Instant.parse("2026-12-06T00:00:00Z"), ZoneId.of("UTC")));

        MerchantLedgerResponse ledger = service.merchantLedger(merchantId);

        assertEquals(0, ledger.merchantPayableBalancePaise(),
            "payable must be zero once the settlement posting debits Merchant Payable");
        assertEquals(3, ledger.entries().size(), "capture + settlement + payout entries must all be listed");
        assertEquals("JE-2", ledger.entries().get(1).entryRef());
        assertEquals("JE-3", ledger.entries().get(2).entryRef());
        assertEquals(3, ledger.totalEntries());
    }

    /**
     * Phase 3 regression: the old merchantLedger summed the balance from
     * the entries of the FIRST 1,000 payments only, so at scale the
     * displayed payable was wrong (measured on the seeded dataset: the
     * old code reported Rs 236,099.25 while the true aggregate over all
     * payments is Rs 3,995,962.99). The balance must come from the SQL
     * aggregate, not from the paged entries. This test FAILS on the old
     * code (it sums the one returned entry: 49,000) and passes on the
     * aggregate path.
     */
    @Test
    void merchantLedgerBalanceComesFromAggregateNotFirstThousandPayments() {
        Payment payment = new Payment();
        payment.setId(paymentId);
        JournalEntry capture = entry("JE-1", "PAYMENT", paymentId.toString(),
            line(null, "1000", 50000, 0),
            line(null, "2000", 0, 49000),
            line(null, "3000", 0, 1000));

        JournalEntryRepository journalRepo = mock(JournalEntryRepository.class);
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        SettlementBatchRepository batchRepo = mock(SettlementBatchRepository.class);
        // The paged entries path returns just this one entry...
        when(journalRepo.findMerchantEntries(eq(tenantId), eq(merchantId), any()))
            .thenReturn(new PageImpl<>(List.of(capture), PageRequest.of(0, 100), 1));
        // ...but the aggregate covers every payment of the merchant.
        when(journalRepo.merchantPayableBalance(tenantId, merchantId)).thenReturn(399_596_299L);

        LedgerService service = new LedgerService(
            journalRepo,
            mock(LedgerAccountRepository.class),
            paymentRepo,
            batchRepo,
            mock(MerchantScopeService.class),
            Clock.fixed(java.time.Instant.parse("2026-12-06T00:00:00Z"), ZoneId.of("UTC")));

        MerchantLedgerResponse ledger = service.merchantLedger(merchantId);

        assertEquals(399_596_299L, ledger.merchantPayableBalancePaise(),
            "balance must be the aggregate over ALL payments, not the sum of the returned page");
        assertEquals(1, ledger.entries().size());
        assertEquals(1, ledger.totalEntries());
    }
}
