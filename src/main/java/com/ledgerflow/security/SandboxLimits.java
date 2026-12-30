package com.ledgerflow.security;

import java.time.Duration;

/**
 * Abuse limits for per-visitor demo sandbox tenants (V10). The demo
 * has no shared login any more: each visitor gets their own sandbox
 * tenant with an operations-manager session, so these caps are what
 * bound what an anonymous visitor can make the server store.
 *
 * <ul>
 *   <li>Creation is rate-limited per client IP (fixed window, the
 *       {@link ApiRateLimiter} pattern): {@value #MAX_CREATIONS_PER_IP}
 *       sandboxes per hour.</li>
 *   <li>A sandbox lives {@link #TTL} (24 h), then the cleanup worker
 *       purges it and an expired session stops authenticating.</li>
 *   <li>Inside a sandbox, creation paths enforce row caps:
 *       {@value #MAX_PAYMENTS} payments, {@value #MAX_MERCHANTS}
 *       merchants, {@value #MAX_IMPORTS} statement imports. The
 *       seeded sample data counts towards the caps.</li>
 * </ul>
 */
public final class SandboxLimits {

    public static final Duration TTL = Duration.ofHours(24);
    public static final int MAX_CREATIONS_PER_IP = 5;
    public static final Duration CREATION_WINDOW = Duration.ofHours(1);
    public static final long MAX_PAYMENTS = 200;
    public static final long MAX_MERCHANTS = 20;
    public static final long MAX_IMPORTS = 10;
    /** Rows per statement file inside a sandbox (entitlement cap). */
    public static final int MAX_IMPORT_ROWS = 1_000;

    private SandboxLimits() {}
}
