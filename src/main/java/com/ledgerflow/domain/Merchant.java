package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.util.UUID;

@Entity
@Table(name = "merchants",
       uniqueConstraints = @UniqueConstraint(
           name = "uq_merchant_tenant_code",
           columnNames = {"tenant_id", "merchant_code"}))
@Getter @Setter @NoArgsConstructor
public class Merchant extends BaseEntity {

    /** Owning tenant (SaaS-2). Every tenant-owned row carries this. */
    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    /** Stable business identifier, e.g. "ACME-RETAIL". Unique per tenant. */
    @Column(name = "merchant_code", nullable = false, length = 64)
    private String merchantCode;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(length = 200)
    private String email;

    /** ACTIVE / SUSPENDED. Suspended merchants cannot take new payments. */
    @Column(nullable = false, length = 32)
    private String status = "ACTIVE";
}
