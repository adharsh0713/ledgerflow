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

    private Money() {}

    /** 2% fee, rounded half-up to the nearest paise. amountPaise must be >= 0. */
    public static long feeFor(long amountPaise) {
        if (amountPaise < 0) {
            throw new IllegalArgumentException("amount must be >= 0, got " + amountPaise);
        }
        // (amount * 2 + 50) / 100 == round-half-up(amount * 0.02)
        return (amountPaise * FEE_PERCENT + 50) / 100;
    }

    /** Fee refunded when part of a capture is refunded: same 2% on the refund. */
    public static long feeRefundFor(long refundPaise) {
        return feeFor(refundPaise);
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
