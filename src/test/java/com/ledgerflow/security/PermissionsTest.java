package com.ledgerflow.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Permission matrix (SAAS §5.3) as implemented: the single source of truth. */
class PermissionsTest {

    @Test
    void auditorIsStrictlyReadOnly() {
        for (String p : new String[]{
                Permissions.PAYMENTS_CREATE, Permissions.PAYMENTS_CAPTURE,
                Permissions.REFUNDS_REQUEST, Permissions.REFUNDS_APPROVE,
                Permissions.SETTLEMENTS_CREATE, Permissions.RECONCILIATION_IMPORT,
                Permissions.EXCEPTIONS_APPROVE_RESOLUTION, Permissions.ADJUSTMENTS_APPROVE,
                Permissions.MEMBERS_INVITE, Permissions.TENANT_UPDATE}) {
            assertFalse(Permissions.roleHas("AUDITOR", p), "auditor must not have " + p);
        }
        assertTrue(Permissions.roleHas("AUDITOR", Permissions.PAYMENTS_READ));
        assertTrue(Permissions.roleHas("AUDITOR", Permissions.AUDIT_READ));
        assertTrue(Permissions.roleHas("AUDITOR", Permissions.LEDGER_READ));
    }

    @Test
    void merchantViewerIsReadOnlyAndNarrow() {
        assertTrue(Permissions.roleHas("MERCHANT_VIEWER", Permissions.PAYMENTS_READ));
        assertTrue(Permissions.roleHas("MERCHANT_VIEWER", Permissions.SETTLEMENTS_READ));
        assertFalse(Permissions.roleHas("MERCHANT_VIEWER", Permissions.PAYMENTS_CREATE));
        assertFalse(Permissions.roleHas("MERCHANT_VIEWER", Permissions.REFUNDS_REQUEST));
        assertFalse(Permissions.roleHas("MERCHANT_VIEWER", Permissions.AUDIT_READ));
        assertFalse(Permissions.roleHas("MERCHANT_VIEWER", Permissions.EXCEPTIONS_READ));
        assertFalse(Permissions.roleHas("MERCHANT_VIEWER", Permissions.MEMBERS_READ));
    }

    @Test
    void operationsManagerCanApproveButOperatorCannot() {
        assertTrue(Permissions.roleHas("OPERATIONS_MANAGER", Permissions.REFUNDS_APPROVE));
        assertTrue(Permissions.roleHas("OPERATIONS_MANAGER", Permissions.ADJUSTMENTS_APPROVE));
        assertFalse(Permissions.roleHas("OPERATIONS_OPERATOR", Permissions.REFUNDS_APPROVE));
        assertFalse(Permissions.roleHas("OPERATIONS_OPERATOR", Permissions.ADJUSTMENTS_APPROVE));
        assertTrue(Permissions.roleHas("OPERATIONS_OPERATOR", Permissions.ADJUSTMENTS_PROPOSE));
        assertTrue(Permissions.roleHas("OPERATIONS_OPERATOR", Permissions.PAYMENTS_CAPTURE));
    }

    @Test
    void reconciliationOperatorCannotPostAdjustments() {
        assertTrue(Permissions.roleHas("RECONCILIATION_OPERATOR", Permissions.RECONCILIATION_IMPORT));
        assertTrue(Permissions.roleHas("RECONCILIATION_OPERATOR", Permissions.EXCEPTIONS_PROPOSE_RESOLUTION));
        assertFalse(Permissions.roleHas("RECONCILIATION_OPERATOR", Permissions.ADJUSTMENTS_PROPOSE));
        assertFalse(Permissions.roleHas("RECONCILIATION_OPERATOR", Permissions.ADJUSTMENTS_APPROVE));
        assertFalse(Permissions.roleHas("RECONCILIATION_OPERATOR", Permissions.PAYMENTS_CAPTURE));
    }

    @Test
    void tenantOwnerHasNoFinancialApprovalPowers() {
        assertFalse(Permissions.roleHas("TENANT_OWNER", Permissions.REFUNDS_APPROVE));
        assertFalse(Permissions.roleHas("TENANT_OWNER", Permissions.ADJUSTMENTS_APPROVE));
        assertFalse(Permissions.roleHas("TENANT_OWNER", Permissions.PAYMENTS_CAPTURE));
        assertTrue(Permissions.roleHas("TENANT_OWNER", Permissions.MEMBERS_INVITE));
        assertTrue(Permissions.roleHas("TENANT_OWNER", Permissions.TENANT_UPDATE));
    }

    @Test
    void platformSupportCannotReadTenantFinancialData() {
        assertFalse(Permissions.roleHas("PLATFORM_SUPPORT", Permissions.LEDGER_READ));
        assertFalse(Permissions.roleHas("PLATFORM_SUPPORT", Permissions.PAYMENTS_READ));
        assertTrue(Permissions.roleHas("PLATFORM_SUPPORT", Permissions.PLATFORM_HEALTH_READ));
        assertTrue(Permissions.roleHas("PLATFORM_ADMIN", Permissions.PLATFORM_TENANTS_MANAGE));
        assertFalse(Permissions.roleHas("PLATFORM_ADMIN", Permissions.PAYMENTS_READ));
    }

    @Test
    void unknownRoleGrantsNothing() {
        assertFalse(Permissions.roleHas("SUPERUSER", Permissions.PAYMENTS_READ));
        assertFalse(Permissions.roleHas(null, Permissions.PAYMENTS_READ));
    }
}
