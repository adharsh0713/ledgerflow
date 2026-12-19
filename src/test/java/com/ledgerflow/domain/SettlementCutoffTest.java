package com.ledgerflow.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Settlement cutoff policy: Asia/Kolkata, period-end 23:59:59 (reliability §7). */
class SettlementCutoffTest {

    @Test
    void defaultCutoffIsPeriodEnd235959AsiaKolkata() {
        // 2026-12-03 23:59:59 +05:30 == 2026-12-03 18:29:59 UTC.
        var cutoff = SettlementCutoff.resolve(LocalDate.of(2026, 12, 3), null);
        assertEquals(Instant.parse("2026-12-03T18:29:59Z"), cutoff.instant());
        assertEquals("Asia/Kolkata", cutoff.timezone());
        assertEquals(SettlementCutoff.POLICY_KOLKATA, cutoff.policy());
    }

    @Test
    void cutoffIsNotUtc235959() {
        var cutoff = SettlementCutoff.resolve(LocalDate.of(2026, 12, 3), null);
        assertEquals(Instant.parse("2026-12-03T18:29:59Z"), cutoff.instant(),
            "UTC 23:59:59 would be 2026-12-03T23:59:59Z — the old (wrong) default");
    }

    @Test
    void explicitCutoffIsHonouredAndRecorded() {
        Instant explicit = Instant.parse("2026-12-03T12:00:00Z");
        var cutoff = SettlementCutoff.resolve(LocalDate.of(2026, 12, 3), explicit);
        assertEquals(explicit, cutoff.instant());
        assertEquals("UTC", cutoff.timezone());
        assertEquals(SettlementCutoff.POLICY_EXPLICIT, cutoff.policy());
    }

    @Test
    void kolkataIsFiveThirtyAheadOfUtc() {
        assertEquals(ZoneId.of("Asia/Kolkata"), SettlementCutoff.ZONE);
    }
}
