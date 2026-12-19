package com.ledgerflow.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

/**
 * Settlement cutoff policy (reliability §7).
 *
 * <p>Settlement periods are interpreted in Asia/Kolkata, not UTC and not
 * server-local time. The default cutoff is period-end at 23:59:59
 * Asia/Kolkata, resolved to a UTC instant and stored on the batch together
 * with the originating timezone and policy, so a batch can always be
 * explained after the fact. An explicitly supplied cutoff instant is
 * honoured as-is and recorded as EXPLICIT_INSTANT (its timezone is UTC,
 * because an instant carries no zone).
 *
 * <p>Pre-V6 batches were cut off at period-end 23:59:59 UTC; they are
 * backfilled with the LEGACY_UTC_PERIOD_END policy, never rewritten.
 */
public final class SettlementCutoff {

    /** The one timezone settlement periods are interpreted in. */
    public static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

    /** Default policy: period-end 23:59:59 Asia/Kolkata. */
    public static final String POLICY_KOLKATA = "PERIOD_END_23_59_59_ASIA_KOLKATA";

    /** An explicit cutoff instant was supplied by the caller. */
    public static final String POLICY_EXPLICIT = "EXPLICIT_INSTANT";

    /** Pre-V6 batches: period-end 23:59:59 UTC (legacy, kept honest). */
    public static final String POLICY_LEGACY_UTC = "LEGACY_UTC_PERIOD_END";

    private SettlementCutoff() {}

    /** Resolved cutoff: the UTC instant plus what produced it. */
    public record ResolvedCutoff(Instant instant, String timezone, String policy) {}

    /** Resolve the cutoff for a period end, honouring an explicit instant. */
    public static ResolvedCutoff resolve(LocalDate periodEnd, Instant explicitCutoffAt) {
        if (explicitCutoffAt != null) {
            return new ResolvedCutoff(explicitCutoffAt, "UTC", POLICY_EXPLICIT);
        }
        Instant cutoff = periodEnd.atTime(LocalTime.of(23, 59, 59)).atZone(ZONE).toInstant();
        return new ResolvedCutoff(cutoff, ZONE.getId(), POLICY_KOLKATA);
    }
}
