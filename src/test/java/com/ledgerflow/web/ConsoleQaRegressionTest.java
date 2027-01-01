package com.ledgerflow.web;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live-QA regressions (1 Jan 2027, sandbox OPERATIONS_MANAGER):
 * wrong TOTP code signed the user out, the Approvals merchant
 * dropdown was empty, Void was offered on CREATED payments, the
 * Administration nav showed for roles without admin access, and the
 * settlement cutoff policy rendered garbled. These pin the console
 * wiring that fixed each one.
 */
class ConsoleQaRegressionTest {

    private String appJs() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/static/app.js")) {
            assertNotNull(in, "static/app.js missing from classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void mfaCredentialChecksDoNotRedirectToLoginOn401() throws Exception {
        String js = appJs();
        assertTrue(js.contains("res.status === 401 && !options.credentialCheck"),
            "401 handling must exempt credential checks");
        assertTrue(js.contains("'/auth/mfa/verify', { method: 'POST', json: { code: code }, credentialCheck: true }"),
            "MFA verify must be a credential check");
        assertTrue(js.contains("'/auth/mfa/disable', { method: 'POST', json: { password: password, code: code }, credentialCheck: true }"),
            "MFA disable must be a credential check");
    }

    @Test
    void approvalsLoaderFillsAdjustmentMerchantSelect() throws Exception {
        String js = appJs();
        int approvals = js.indexOf("sectionLoaders.approvals = function () {");
        assertTrue(approvals >= 0, "approvals loader missing");
        String loader = js.substring(approvals, approvals + 400);
        assertTrue(loader.contains("fetchMerchants().then(fillAdminSelects)"),
            "approvals loader must fill the adjustment merchant select");
    }

    @Test
    void voidOnlyOfferedFromAuthorized() throws Exception {
        String js = appJs();
        assertFalse(js.contains("p.status === 'CREATED' && hasPerm('payments.void')"),
            "Void must not be offered on CREATED payments");
        assertTrue(js.contains("p.status === 'AUTHORIZED' && hasPerm('payments.void')"),
            "Void must stay offered on AUTHORIZED payments");
    }

    @Test
    void adminNavRequiresAdminPermissionNotTenantRead() throws Exception {
        String js = appJs();
        assertFalse(js.contains("hasPerm('plan.read') || hasPerm('tenant.read')) tabs.push({ id: 'admin'"),
            "tenant.read alone must not show Administration");
        assertTrue(js.contains("hasPerm('members.read') || hasPerm('api_credentials.manage') || hasPerm('plan.read')) tabs.push({ id: 'admin'"),
            "Administration nav must require an admin permission");
    }

    @Test
    void settlementCutoffPolicyHasReadableLabel() throws Exception {
        String js = appJs();
        assertTrue(js.contains("PERIOD_END_23_59_59_ASIA_KOLKATA: 'period end 23:59:59 Asia/Kolkata'"),
            "cutoff policy must render readably");
    }
}
