package com.ledgerflow.security;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tenant holder semantics + RLS checkout value (SAAS §9.5, DEMO-017). */
class TenantContextHolderTest {

    @Test
    void unsetHolderFallsBackToDefaultTenant() {
        TenantContextHolder.clear();
        assertEquals(TenantContextHolder.DEFAULT_TENANT_ID, TenantContextHolder.get());
        assertFalse(TenantContextHolder.hasExplicitTenant());
    }

    @Test
    void explicitTenantIsReturned() {
        UUID tenant = UUID.randomUUID();
        try {
            TenantContextHolder.set(tenant);
            assertEquals(tenant, TenantContextHolder.get());
            assertTrue(TenantContextHolder.hasExplicitTenant());
        } finally {
            TenantContextHolder.clear();
        }
    }

    @Test
    void noTenantSentinelMeansFailClosed() {
        try {
            TenantContextHolder.setNoTenant();
            assertTrue(TenantContextHolder.isNoTenant());
            // The RLS value for an explicit no-tenant context is the empty
            // string, which matches no tenant_id (fail closed).
            assertEquals("", TenantAwareDataSource.effectiveTenantValue());
        } finally {
            TenantContextHolder.clear();
        }
    }

    @Test
    void checkoutValueMatchesHolder() {
        UUID tenant = UUID.randomUUID();
        try {
            TenantContextHolder.set(tenant);
            assertEquals(tenant.toString(), TenantAwareDataSource.effectiveTenantValue());
            TenantContextHolder.clear();
            assertEquals(TenantContextHolder.DEFAULT_TENANT_ID.toString(),
                TenantAwareDataSource.effectiveTenantValue());
        } finally {
            TenantContextHolder.clear();
        }
    }
}
