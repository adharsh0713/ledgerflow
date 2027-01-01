package com.ledgerflow.domain;

/**
 * Money handling for LedgerFlow.
 *
 * Rule 1 of the whole project: money is stored as integer minor units
 * (paise, 1 INR = 100 paise) in a {@code long}. Never float/double.
 * Floating point cannot represent most decimal amounts exactly, so it
 * silently creates or destroys paise - unacceptable in a ledger.
 *
 * Fee policy (see docs/ACCOUNTING_POLICY.md): 2% of the captured amount,
 * rounded half-up to the nearest paise, e.g. Rs 100.00 (10_000 paise) ->
 * fee Rs 2.00 (200 paise), merchant payable Rs 98.00 (9_800 paise).
 *
 * The 2% fee and the INR-only currency are frozen policy constants,
 * deliberately NOT configuration knobs: they are used from JPA entities
 * ({@code Payment.netPayablePaise}) and other static contexts that cannot
 * receive an injected {@code @ConfigurationProperties} bean, so wiring
 * them through application.yml would need a fragile static bridge whose
 * value could silently differ between plain unit tests and the running
 * app. application.yml therefore carries no {@code ledgerflow.fee.percent}
 * or {@code ledgerflow.currency} key; changing the fee or currency means
 * changing FEE_PERCENT / CURRENCY here (plus the matching DB check
 * constraints and accounting docs).
 */
public final class Money {

    public static final String CURRENCY = "INR";
    public static final int FEE_PERCENT = 2;

    /**
     * Upper bound on a single payment amount: 10,000,000,000 paise
     * (Rs 10 crore). No upper bound existed before Phase 5, so
     * {@link #feeFor} could overflow a {@code long} near Long.MAX_VALUE
     * ({@code amount * 2 + 50} wraps). The bound is far above any plausible
     * single merchant payment in this simulated processor and far below
     * any overflow: fee arithmetic stays exact past 10^18, and even
     * summing 100,000 max-size payments stays below Long.MAX_VALUE.
     * Enforced in three places: here (application), {@code @Max} on the
     * request DTOs (API validation), and a CHECK constraint in V8
     * (database). See docs/ACCOUNTING_POLICY.md.
     */
    public static final long MAX_AMOUNT_PAISE = 10_000_000_000L;

    /** Reject an amount outside [0, {@link #MAX_AMOUNT_PAISE}]. */
    public static void checkAmount(long amountPaise) {
        if (amountPaise < 0 || amountPaise > MAX_AMOUNT_PAISE) {
            throw new IllegalArgumentException(
                "amount must be between 0 and " + MAX_AMOUNT_PAISE + " paise");
        }
    }

    private Money() {}

    /** 2% fee, rounded half-up to the nearest paise. amountPaise must be >= 0. */
    public static long feeFor(long amountPaise) {
        checkAmount(amountPaise);
        // (amount * 2 + 50) / 100 == round-half-up(amount * 0.02).
        // Overflow is impossible here: checkAmount caps the amount at
        // 10^10, so amount * 2 is at most 2*10^10, far below Long.MAX_VALUE.
        return (amountPaise * FEE_PERCENT + 50) / 100;
    }

    /**
     * Total fee refunded for a cumulative refunded amount: same 2% on
     * the refunded total. Settlement and net-payable math are defined
     * on this cumulative figure, so the ledger must reverse exactly
     * this much across however many refund calls it takes.
     */
    public static long feeRefundFor(long refundPaise) {
        return feeFor(refundPaise);
    }

    /**
     * Fee reversed by ONE refund call of {@code refundPaise} when
     * {@code refundedBeforePaise} was already refunded: the increase
     * in the cumulative fee refund. Cumulative-aware, so split refunds
     * reverse the same total fee as one refund of the same sum.
     * Pricing each slice on its own (feeRefundFor(slice)) over-reverses
     * at rounding boundaries — two 25-paise refunds would reverse
     * 1 + 1 = 2 paise against a 1-paise fee on 50 — stranding a
     * 1-paise merchant-payable residual the settlement net (0) can
     * never pay out (audit LF-006).
     */
    public static long feeRefundForSlice(long refundedBeforePaise, long refundPaise) {
        checkAmount(refundedBeforePaise);
        checkAmount(refundPaise);
        return feeRefundFor(refundedBeforePaise + refundPaise)
            - feeRefundFor(refundedBeforePaise);
    }

    /** Net amount payable to the merchant for a capture. */
    public static long netPayableFor(long capturedPaise) {
        return capturedPaise - feeFor(capturedPaise);
    }

    /** Format paise as "Rs 123.45" for logs / responses. */
    public static String format(long paise) {
        return String.format("Rs %d.%02d", paise / 100, Math.abs(paise % 100));
    }
}
