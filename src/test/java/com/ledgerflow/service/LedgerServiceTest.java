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
        when(paymentRepo.findByTenantIdAndMerchantId(eq(tenantId), eq(merchantId), eq(PageRequest.of(0, 1000))))
            .thenReturn(new PageImpl<>(List.of(payment), PageRequest.of(0, 1000), 1));
        when(batchRepo.findByTenantIdAndMerchantId(tenantId, merchantId))
            .thenReturn(List.of(batch));
        when(journalRepo.findByTenantIdAndBusinessRefInOrderByPostedAtAsc(eq(tenantId), any()))
            .thenReturn(List.of(capture, settlement, payout));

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
        // The fix itself: the journal lookup must be asked for the batch
        // id as well as the payment id, otherwise the settlement/payout
        // entries are never returned. This assertion is what makes the
        // test fail on the old payment-refs-only code (red-green verified).
        org.mockito.ArgumentCaptor<java.util.List<String>> refsCaptor =
            org.mockito.ArgumentCaptor.forClass(java.util.List.class);
        verify(journalRepo).findByTenantIdAndBusinessRefInOrderByPostedAtAsc(eq(tenantId), refsCaptor.capture());
        assertTrue(refsCaptor.getValue().contains(paymentId.toString()), "payment id must be looked up");
        assertTrue(refsCaptor.getValue().contains(batchId.toString()), "batch id must be looked up");
    }
}
