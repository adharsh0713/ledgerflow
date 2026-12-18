package com.ledgerflow.repository;

import com.ledgerflow.domain.JournalEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.UUID;

public interface JournalEntryRepository extends JpaRepository<JournalEntry, UUID> {

    List<JournalEntry> findByTenantIdAndBusinessRefInOrderByPostedAtAsc(UUID tenantId, List<String> businessRefs);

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
