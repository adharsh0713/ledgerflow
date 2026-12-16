package com.ledgerflow.domain;

/** Settlement batch lifecycle. Batches are immutable once COMPLETED. */
public enum SettlementStatus {
    PENDING, PROCESSED, COMPLETED, FAILED
}
