package com.ledgerflow.security;

import java.util.UUID;

/**
 * Request-scoped tenant holder (SAAS §9.5/§10).
 *
 * <p>Semantics: {@link #get()} returns the explicitly set tenant, or the
 * seeded default tenant when nothing was set (direct service calls from
 * tests / internal jobs, which have no HTTP request). {@link #setNoTenant()}
 * marks an explicit "no tenant" state used by fail-closed checks and by
 * DEMO-017: with no tenant, RLS returns no rows and the resolver refuses
 * tenant access. The holder is always cleared at the end of a request by
 * {@code TenantContextFilter}.
 */
public final class TenantContextHolder {

    /** Seeded default tenant (Flyway V4). Every pre-existing row lives here. */
    public static final UUID DEFAULT_TENANT_ID =
        UUID.fromString("00000000-0000-0000-0000-000000000001");

    /** Sentinel meaning "explicitly no tenant" (fail closed). */
    public static final UUID NO_TENANT = new UUID(0L, 0L);

    private static final ThreadLocal<UUID> CURRENT = new ThreadLocal<>();

    private TenantContextHolder() {}

    public static void set(UUID tenantId) {
        CURRENT.set(tenantId);
    }

    public static void setNoTenant() {
        CURRENT.set(NO_TENANT);
    }

    /** Raw value: null when nothing was set, NO_TENANT when explicitly empty. */
    public static UUID getRaw() {
        return CURRENT.get();
    }

    /** Effective tenant: the set value, or the default tenant when unset. */
    public static UUID get() {
        UUID raw = CURRENT.get();
        return raw == null ? DEFAULT_TENANT_ID : raw;
    }

    /** True when an explicit tenant (not the default fallback, not NO_TENANT) is set. */
    public static boolean hasExplicitTenant() {
        UUID raw = CURRENT.get();
        return raw != null && !NO_TENANT.equals(raw);
    }

    public static boolean isNoTenant() {
        return NO_TENANT.equals(CURRENT.get());
    }

    public static void clear() {
        CURRENT.remove();
    }
}
