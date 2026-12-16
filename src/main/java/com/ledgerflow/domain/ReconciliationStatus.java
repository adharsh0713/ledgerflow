package com.ledgerflow.domain;

public enum ReconciliationStatus {
    MATCHED, AMOUNT_MISMATCH, DATE_MISMATCH, UNMATCHED_EXTERNAL, AMBIGUOUS
}
