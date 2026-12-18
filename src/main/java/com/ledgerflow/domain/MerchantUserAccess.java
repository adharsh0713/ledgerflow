package com.ledgerflow.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.UUID;

/**
 * Which merchant(s) a Merchant Viewer membership may access (SAAS §5.4).
 * Merchant scope is enforced on every backend request; the UI picker is
 * never the access control.
 */
@Entity
@Table(name = "merchant_user_access",
       uniqueConstraints = @UniqueConstraint(
           name = "uq_merchant_access",
           columnNames = {"membership_id", "merchant_id"}))
@Getter @Setter @NoArgsConstructor
public class MerchantUserAccess extends BaseEntity {

    @Column(name = "tenant_id", nullable = false, columnDefinition = "uuid")
    private UUID tenantId;

    @Column(name = "membership_id", nullable = false, columnDefinition = "uuid")
    private UUID membershipId;

    @Column(name = "merchant_id", nullable = false, columnDefinition = "uuid")
    private UUID merchantId;
}
