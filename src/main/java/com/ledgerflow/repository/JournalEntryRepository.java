package com.ledgerflow.repository;

import com.ledgerflow.domain.JournalEntry;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface JournalEntryRepository extends JpaRepository<JournalEntry, UUID> {

    List<JournalEntry> findByTenantIdAndBusinessRefInOrderByPostedAtAsc(UUID tenantId, List<String> businessRefs);

    /**
     * Phase 3: paged entries for a merchant, ordered by posted date, with
     * no IN list of payment ids. The old merchantLedger built a refs list
     * of up to 1,000 payment ids + batch ids and loaded every entry in one
     * list; this pages entries directly via EXISTS on the merchant's
     * payments and batches. Entries keyed by anything else (e.g. an
     * adjustment id) are excluded, exactly as the old refs list excluded
     * them.
     */
    @Query(value = "select e.* from journal_entries e where e.tenant_id = :tenantId "
                 + "and (exists (select 1 from payments p where p.id = e.business_ref::uuid "
                 + "              and p.tenant_id = :tenantId and p.merchant_id = :merchantId) "
                 + "   or exists (select 1 from settlement_batches b where b.id = e.business_ref::uuid "
                 + "              and b.tenant_id = :tenantId and b.merchant_id = :merchantId)) "
                 + "order by e.posted_at asc, e.id asc",
           countQuery = "select count(*) from journal_entries e where e.tenant_id = :tenantId "
                 + "and (exists (select 1 from payments p where p.id = e.business_ref::uuid "
                 + "              and p.tenant_id = :tenantId and p.merchant_id = :merchantId) "
                 + "   or exists (select 1 from settlement_batches b where b.id = e.business_ref::uuid "
                 + "              and b.tenant_id = :tenantId and b.merchant_id = :merchantId))",
           nativeQuery = true)
    Page<JournalEntry> findMerchantEntries(@Param("tenantId") UUID tenantId,
                                          @Param("merchantId") UUID merchantId,
                                          Pageable pageable);

    /**
     * Phase 3: merchant payable balance as one SQL aggregate, without
     * loading any journal entry or line into the heap. A merchant's
     * entries are keyed by payment id (capture/refund/reversal/
     * adjustment) or settlement batch id (settlement/payout), so the
     * balance is the sum over Merchant Payable (2000) lines on entries
     * whose business_ref is one of the merchant's payment ids or batch
     * ids. Measured against the old path in bench/baseline-explain.txt
     * (Q5b, 66 ms single query vs ~950 lazy-load round trips) and
     * verified equal to the row-by-row sum on the seeded dataset
     * (399,596,299 paise). The old code also truncated the balance to
     * the first 1,000 payments; this aggregate covers all of them.
     */
    @Query(value = "select coalesce(sum(l.credit_paise - l.debit_paise), 0) "
                 + "from journal_entry_lines l "
                 + "join journal_entries e on e.id = l.journal_entry_id "
                 + "join ledger_accounts a on a.id = l.ledger_account_id and a.code = '2000' "
                 + "where e.tenant_id = :tenantId "
                 + "and (exists (select 1 from payments p where p.id = e.business_ref::uuid "
                 + "              and p.tenant_id = :tenantId and p.merchant_id = :merchantId) "
                 + "   or exists (select 1 from settlement_batches b where b.id = e.business_ref::uuid "
                 + "              and b.tenant_id = :tenantId and b.merchant_id = :merchantId))",
           nativeQuery = true)
    long merchantPayableBalance(@Param("tenantId") UUID tenantId,
                                @Param("merchantId") UUID merchantId);

    /**
     * the merchantPayableBalance aggregate
     * generalised to a merchant set (a merchant viewer's assigned
     * merchants) or the whole tenant (flag 0). Identical semantics to
     * {@link #merchantPayableBalance}: Merchant Payable (2000)
     * credits minus debits on entries keyed by a payment id or a
     * settlement batch id of an in-scope merchant. With flag 0 the
     * tenant total is therefore exactly the sum of the per-merchant
     * balances; manual-adjustment entries (keyed by adjustment id,
     * not attributable to a merchant in the existing ledger view) are
     * excluded in both, as they already are per merchant. Flag 1
     * restricts to the given merchants; the id set is never empty
     * (one dummy id when flag 0) so the IN lists stay valid.
     */
    @Query(value = "select coalesce(sum(l.credit_paise - l.debit_paise), 0) "
                 + "from journal_entry_lines l "
                 + "join journal_entries e on e.id = l.journal_entry_id "
                 + "join ledger_accounts a on a.id = l.ledger_account_id and a.code = '2000' "
                 + "where e.tenant_id = :tenantId "
                 + "and (exists (select 1 from payments p where p.id = e.business_ref::uuid "
                 + "              and p.tenant_id = :tenantId "
                 + "              and (:merchantScoped = 0 or p.merchant_id in (:merchantIds))) "
                 + "   or exists (select 1 from settlement_batches b where b.id = e.business_ref::uuid "
                 + "              and b.tenant_id = :tenantId "
                 + "              and (:merchantScoped = 0 or b.merchant_id in (:merchantIds))))",
           nativeQuery = true)
    long merchantPayableBalanceScoped(@Param("tenantId") UUID tenantId,
                                      @Param("merchantScoped") int merchantScoped,
                                      @Param("merchantIds") java.util.Collection<UUID> merchantIds);

    /** Independent balance verification: sum of debits / credits per account. */
    @Query(value = "select a.code, coalesce(sum(l.debit_paise),0) as debits, "
                 + "coalesce(sum(l.credit_paise),0) as credits "
                 + "from journal_entry_lines l join ledger_accounts a on a.id = l.ledger_account_id "
                 + "group by a.code order by a.code", nativeQuery = true)
    List<Object[]> accountTotals();

    /** Every journal entry must balance: returns entry_refs whose debits != credits. */
    @Query(value = "select e.entry_ref from journal_entries e "
                 + "join journal_entry_lines l on l.journal_entry_id = e.id "
                 + "group by e.id, e.entry_ref "
                 + "having sum(l.debit_paise) <> sum(l.credit_paise)", nativeQuery = true)
    List<String> findUnbalancedEntryRefs();
}
