package com.ledgerflow.security;

import java.util.Map;
import java.util.Set;

/**
 * Stable permission codes (SAAS §5.2) and the role-to-permission mapping
 * from the §5.3 matrix. This is the single source of truth: controllers
 * and services check these codes, never role-name strings scattered
 * through the codebase.
 *
 * <p>Matrix notes (SAAS §4.3/§5.3): Tenant Owner has no financial approval
 * powers merely by being owner; Auditor and Merchant Viewer are strictly
 * read-only; a manager cannot approve their own proposal (enforced in
 * the approval services, not here).
 */
public final class Permissions {

    private Permissions() {}

    public static final String TENANT_READ = "tenant.read";
    public static final String TENANT_UPDATE = "tenant.update";
    public static final String MEMBERS_READ = "members.read";
    public static final String MEMBERS_INVITE = "members.invite";
    public static final String MEMBERS_UPDATE_ROLE = "members.update_role";
    public static final String MEMBERS_DISABLE = "members.disable";
    public static final String MERCHANTS_READ = "merchants.read";
    public static final String MERCHANTS_CREATE = "merchants.create";
    public static final String MERCHANTS_UPDATE = "merchants.update";
    public static final String MERCHANTS_ASSIGN = "merchants.assign";
    public static final String PAYMENTS_READ = "payments.read";
    public static final String PAYMENTS_CREATE = "payments.create";
    public static final String PAYMENTS_AUTHORIZE = "payments.authorize";
    public static final String PAYMENTS_CAPTURE = "payments.capture";
    public static final String PAYMENTS_VOID = "payments.void";
    public static final String REFUNDS_READ = "refunds.read";
    public static final String REFUNDS_REQUEST = "refunds.request";
    public static final String REFUNDS_APPROVE = "refunds.approve";
    public static final String LEDGER_READ = "ledger.read";
    public static final String LEDGER_EXPORT = "ledger.export";
    public static final String SETTLEMENTS_READ = "settlements.read";
    public static final String SETTLEMENTS_CREATE = "settlements.create";
    public static final String SETTLEMENTS_PROCESS = "settlements.process";
    public static final String SETTLEMENTS_CANCEL = "settlements.cancel";
    public static final String RECONCILIATION_IMPORT = "reconciliation.import";
    public static final String RECONCILIATION_RUN = "reconciliation.run";
    public static final String RECONCILIATION_READ = "reconciliation.read";
    public static final String EXCEPTIONS_READ = "exceptions.read";
    public static final String EXCEPTIONS_ASSIGN = "exceptions.assign";
    public static final String EXCEPTIONS_NOTE = "exceptions.note";
    public static final String EXCEPTIONS_PROPOSE_RESOLUTION = "exceptions.propose_resolution";
    public static final String EXCEPTIONS_APPROVE_RESOLUTION = "exceptions.approve_resolution";
    public static final String ADJUSTMENTS_PROPOSE = "adjustments.propose";
    public static final String ADJUSTMENTS_APPROVE = "adjustments.approve";
    public static final String ADJUSTMENTS_POST = "adjustments.post";
    public static final String REPORTS_READ = "reports.read";
    public static final String REPORTS_EXPORT = "reports.export";
    public static final String AUDIT_READ = "audit.read";
    public static final String AUDIT_EXPORT = "audit.export";
    public static final String API_CREDENTIALS_MANAGE = "api_credentials.manage";
    public static final String PLAN_READ = "plan.read";
    public static final String PLATFORM_TENANTS_MANAGE = "platform.tenants.manage";
    public static final String PLATFORM_HEALTH_READ = "platform.health.read";
    public static final String PLATFORM_SUPPORT_ACCESS = "platform.support_access.request";

    private static final Set<String> READ_ONLY = Set.of(
        TENANT_READ, MERCHANTS_READ, PAYMENTS_READ, REFUNDS_READ, LEDGER_READ,
        LEDGER_EXPORT, SETTLEMENTS_READ, RECONCILIATION_READ, EXCEPTIONS_READ,
        REPORTS_READ, REPORTS_EXPORT, AUDIT_READ, AUDIT_EXPORT, PLAN_READ);

    private static final Map<String, Set<String>> BY_ROLE = Map.ofEntries(
        Map.entry("TENANT_OWNER", Set.of(
            TENANT_READ, TENANT_UPDATE, MEMBERS_READ, MEMBERS_INVITE, MEMBERS_UPDATE_ROLE,
            MEMBERS_DISABLE, MERCHANTS_READ, MERCHANTS_CREATE, MERCHANTS_UPDATE, MERCHANTS_ASSIGN,
            PAYMENTS_READ, REFUNDS_READ, LEDGER_READ, SETTLEMENTS_READ, RECONCILIATION_READ,
            EXCEPTIONS_READ, REPORTS_READ, REPORTS_EXPORT, AUDIT_READ, API_CREDENTIALS_MANAGE,
            PLAN_READ)),
        Map.entry("TENANT_ADMIN", Set.of(
            TENANT_READ, TENANT_UPDATE, MEMBERS_READ, MEMBERS_INVITE, MEMBERS_UPDATE_ROLE,
            MEMBERS_DISABLE, MERCHANTS_READ, MERCHANTS_CREATE, MERCHANTS_UPDATE, MERCHANTS_ASSIGN,
            PAYMENTS_READ, REFUNDS_READ, LEDGER_READ, SETTLEMENTS_READ, RECONCILIATION_READ,
            EXCEPTIONS_READ, REPORTS_READ, REPORTS_EXPORT, AUDIT_READ, API_CREDENTIALS_MANAGE,
            PLAN_READ)),
        Map.entry("OPERATIONS_MANAGER", Set.of(
            TENANT_READ, MERCHANTS_READ, MERCHANTS_CREATE, MERCHANTS_UPDATE,
            PAYMENTS_READ, PAYMENTS_CREATE, PAYMENTS_AUTHORIZE, PAYMENTS_CAPTURE, PAYMENTS_VOID,
            REFUNDS_READ, REFUNDS_REQUEST, REFUNDS_APPROVE,
            LEDGER_READ, LEDGER_EXPORT,
            SETTLEMENTS_READ, SETTLEMENTS_CREATE, SETTLEMENTS_PROCESS, SETTLEMENTS_CANCEL,
            RECONCILIATION_IMPORT, RECONCILIATION_RUN, RECONCILIATION_READ,
            EXCEPTIONS_READ, EXCEPTIONS_ASSIGN, EXCEPTIONS_NOTE,
            EXCEPTIONS_PROPOSE_RESOLUTION, EXCEPTIONS_APPROVE_RESOLUTION,
            ADJUSTMENTS_PROPOSE, ADJUSTMENTS_APPROVE, ADJUSTMENTS_POST,
            REPORTS_READ, REPORTS_EXPORT, AUDIT_READ)),
        Map.entry("OPERATIONS_OPERATOR", Set.of(
            TENANT_READ, MERCHANTS_READ,
            PAYMENTS_READ, PAYMENTS_CREATE, PAYMENTS_AUTHORIZE, PAYMENTS_CAPTURE, PAYMENTS_VOID,
            REFUNDS_READ, REFUNDS_REQUEST,
            LEDGER_READ,
            SETTLEMENTS_READ, SETTLEMENTS_CREATE, SETTLEMENTS_PROCESS,
            RECONCILIATION_READ, EXCEPTIONS_READ,
            ADJUSTMENTS_PROPOSE,
            REPORTS_READ, REPORTS_EXPORT, AUDIT_READ)),
        Map.entry("RECONCILIATION_OPERATOR", Set.of(
            TENANT_READ, MERCHANTS_READ, PAYMENTS_READ, REFUNDS_READ, LEDGER_READ,
            SETTLEMENTS_READ,
            RECONCILIATION_IMPORT, RECONCILIATION_RUN, RECONCILIATION_READ,
            EXCEPTIONS_READ, EXCEPTIONS_ASSIGN, EXCEPTIONS_NOTE, EXCEPTIONS_PROPOSE_RESOLUTION,
            REPORTS_READ, REPORTS_EXPORT, AUDIT_READ)),
        Map.entry("AUDITOR", Set.copyOf(READ_ONLY)),
        Map.entry("MERCHANT_VIEWER", Set.of(
            MERCHANTS_READ, PAYMENTS_READ, REFUNDS_READ, LEDGER_READ,
            SETTLEMENTS_READ, REPORTS_READ, REPORTS_EXPORT)),
        Map.entry("PLATFORM_ADMIN", Set.of(
            PLATFORM_TENANTS_MANAGE, PLATFORM_HEALTH_READ, TENANT_READ, AUDIT_READ)),
        Map.entry("PLATFORM_SUPPORT", Set.of(
            PLATFORM_HEALTH_READ, PLATFORM_SUPPORT_ACCESS, TENANT_READ))
    );

    /** Permissions granted to a tenant role. Unknown roles grant nothing. */
    public static Set<String> forRole(String role) {
        if (role == null) return Set.of();
        return BY_ROLE.getOrDefault(role, Set.of());
    }

    public static boolean roleHas(String role, String permission) {
        return forRole(role).contains(permission);
    }
}
