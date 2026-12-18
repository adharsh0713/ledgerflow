package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.UUID;

/**
 * Plan / entitlement metadata for a tenant (SAAS §13). No real billing in
 * v1: this is workspace entitlement metadata only, changed by a Platform
 * Administrator. Limits are enforced when resources are created.
 */
@Entity
@Table(name = "tenant_entitlements")
@Getter @Setter @NoArgsConstructor
public class TenantEntitlement extends BaseEntity {

    @Column(name = "tenant_id", nullable = false, unique = true, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(name = "plan_code", nullable = false, length = 64)
    private String planCode = "DEVELOPMENT";

    @Column(name = "max_merchants")
    private Integer maxMerchants = 25;

    @Column(name = "max_users")
    private Integer maxUsers = 50;

    @Column(name = "max_import_rows")
    private Integer maxImportRows = 10_000;

    @Column(name = "monthly_transaction_limit")
    private Integer monthlyTransactionLimit;
}
