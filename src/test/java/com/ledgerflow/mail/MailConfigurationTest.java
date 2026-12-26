package com.ledgerflow.mail;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Startup validation: selecting {@code smtp} with
 * an incomplete configuration must fail fast naming the missing
 * setting — never silently fall back to logging.
 */
class MailConfigurationTest {

    private MailProperties props(String provider) {
        MailProperties p = new MailProperties();
        p.setProvider(provider);
        return p;
    }

    private MailProperties smtpProps() {
        MailProperties p = props("smtp");
        p.getSmtp().setHost("smtp.example.com");
        p.getSmtp().setPort(587);
        p.getSmtp().setUsername("ledgerflow");
        p.getSmtp().setPassword("secret");
        p.getSmtp().setFrom("noreply@ledgerflow.app");
        return p;
    }

    @Test
    void logProviderIsTheDefaultAndNeedsNoSmtpSettings() {
        MailProvider provider = new MailConfiguration().mailProvider(props("log"));
        assertInstanceOf(LoggingMailProvider.class, provider);
    }

    @Test
    void completeSmtpConfigBuildsTheSmtpProvider() {
        MailProvider provider = new MailConfiguration().mailProvider(smtpProps());
        assertInstanceOf(SmtpMailProvider.class, provider);
    }

    @Test
    void smtpSenderVerifiesTheServerHostnameWhenTlsIsOn() {
        // GHSA-9wxp-w4px-32vh: Boot's mail auto-configuration does not
        // enable SSL hostname verification. The hand-built sender must
        // set mail.smtp.ssl.checkserveridentity — the property the
        // advisory itself names as the fix.
        java.util.Properties props = MailConfiguration.createSender(smtpProps().getSmtp())
            .getJavaMailProperties();
        assertEquals("true", props.getProperty("mail.smtp.ssl.checkserveridentity"));
        assertEquals("true", props.getProperty("mail.smtp.starttls.enable"));
        assertEquals("true", props.getProperty("mail.smtp.auth"));
    }

    @Test
    void smtpSenderWithoutTlsSetsNoHostnameCheck() {
        MailProperties p = smtpProps();
        p.getSmtp().setTls(false);
        java.util.Properties props = MailConfiguration.createSender(p.getSmtp())
            .getJavaMailProperties();
        assertEquals("false", props.getProperty("mail.smtp.starttls.enable"));
        assertEquals(null, props.getProperty("mail.smtp.ssl.checkserveridentity"),
            "with no TLS there is nothing to verify — and tls=false is dev-only anyway");
    }

    @Test
    void smtpWithMissingHostFailsNamingTheHost() {
        MailProperties p = smtpProps();
        p.getSmtp().setHost("  ");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> new MailConfiguration().mailProvider(p));
        assertTrue(ex.getMessage().contains("ledgerflow.mail.smtp.host"), ex.getMessage());
    }

    @Test
    void smtpWithMissingPasswordFailsNamingThePassword() {
        MailProperties p = smtpProps();
        p.getSmtp().setPassword("");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> new MailConfiguration().mailProvider(p));
        assertTrue(ex.getMessage().contains("ledgerflow.mail.smtp.password"), ex.getMessage());
    }

    @Test
    void smtpWithMissingFromFailsNamingTheFromAddress() {
        MailProperties p = smtpProps();
        p.getSmtp().setFrom("");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> new MailConfiguration().mailProvider(p));
        assertTrue(ex.getMessage().contains("ledgerflow.mail.smtp.from"), ex.getMessage());
    }

    @Test
    void smtpWithMissingUsernameFailsNamingTheUsername() {
        MailProperties p = smtpProps();
        p.getSmtp().setUsername(null);
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> new MailConfiguration().mailProvider(p));
        assertTrue(ex.getMessage().contains("ledgerflow.mail.smtp.username"), ex.getMessage());
    }

    @Test
    void smtpWithSeveralMissingSettingsNamesThemAll() {
        MailProperties p = props("smtp");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> new MailConfiguration().mailProvider(p));
        assertTrue(ex.getMessage().contains("ledgerflow.mail.smtp.host"), ex.getMessage());
        assertTrue(ex.getMessage().contains("ledgerflow.mail.smtp.username"), ex.getMessage());
        assertTrue(ex.getMessage().contains("ledgerflow.mail.smtp.password"), ex.getMessage());
        assertTrue(ex.getMessage().contains("ledgerflow.mail.smtp.from"), ex.getMessage());
    }

    @Test
    void smtpWithOutOfRangePortFailsNamingThePort() {
        MailProperties p = smtpProps();
        p.getSmtp().setPort(0);
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> new MailConfiguration().mailProvider(p));
        assertTrue(ex.getMessage().contains("ledgerflow.mail.smtp.port"), ex.getMessage());
    }

    @Test
    void unknownProviderFailsNamingTheValue() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> new MailConfiguration().mailProvider(props("carrier-pigeon")));
        assertTrue(ex.getMessage().contains("ledgerflow.mail.provider"), ex.getMessage());
        assertTrue(ex.getMessage().contains("carrier-pigeon"), ex.getMessage());
    }

    @Test
    void invalidBaseUrlFailsFastForEitherProvider() {
        MailProperties p = props("log");
        p.setBaseUrl("not-a-url");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> new MailConfiguration().mailProvider(p));
        assertTrue(ex.getMessage().contains("ledgerflow.mail.base-url"), ex.getMessage());
    }
}
