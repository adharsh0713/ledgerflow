package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "merchants")
@Getter @Setter @NoArgsConstructor
public class Merchant extends BaseEntity {

    /** Stable business identifier, e.g. "ACME-RETAIL". Unique. */
    @Column(name = "merchant_code", nullable = false, unique = true, length = 64)
    private String merchantCode;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(length = 200)
    private String email;

    /** ACTIVE / SUSPENDED. Suspended merchants cannot take new payments. */
    @Column(nullable = false, length = 32)
    private String status = "ACTIVE";
}
