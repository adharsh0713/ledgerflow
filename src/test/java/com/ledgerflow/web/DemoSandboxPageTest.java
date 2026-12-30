package com.ledgerflow.web;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Demo sandbox page regression (V10): landing and login offer
 * "Try the demo" (wired in app.js to POST /api/v1/demo/sandbox) and
 * no page carries demo credentials or demo-login chips any more —
 * the seeded demo accounts are disabled, so advertising them would
 * send visitors to a login that can never work.
 */
class DemoSandboxPageTest {

    private String asset(String name) throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/static/" + name)) {
            assertNotNull(in, "static/" + name + " missing from classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void landingAndLoginOfferTryTheDemo() throws Exception {
        assertTrue(asset("index.html").contains("data-demo-sandbox"),
            "landing page must offer Try the demo");
        assertTrue(asset("index.html").contains("Try the demo"));
        assertTrue(asset("login.html").contains("data-demo-sandbox"),
            "login page must offer Try the demo");
        assertTrue(asset("app.js").contains("/demo/sandbox"),
            "app.js must wire the demo button to the sandbox endpoint");
    }

    @Test
    void noPageCarriesDemoCredentials() throws Exception {
        for (String page : new String[] {"index.html", "login.html", "console.html", "app.js"}) {
            String content = asset(page);
            assertFalse(content.contains("data-pass="), page + " still carries a demo password");
            assertFalse(content.contains("demo-logins"), page + " still has demo login UI");
            assertFalse(content.contains("Sign in as operator"), page + " still offers demo login");
            assertFalse(content.contains("?user=operator"), page + " still links a demo login");
        }
    }
}
