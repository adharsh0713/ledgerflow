package com.ledgerflow.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Selects the {@link MailProvider} bean and fails fast on bad mail
 * configuration.
 *
 * <p>Rules:
 * <ul>
 *   <li>{@code provider=log} (the default) → {@link LoggingMailProvider}.
 *       No SMTP settings are needed and none are read.</li>
 *   <li>{@code provider=smtp} → {@link SmtpMailProvider} over a
 *       {@code JavaMailSenderImpl} built from
 *       {@code ledgerflow.mail.smtp.*}. If any required setting is
 *       missing (host, username, password, from) or the port is out
 *       of range, startup fails with an
 *       {@code IllegalStateException} naming the missing setting —
 *       the app NEVER silently falls back to logging when SMTP was
 *       requested. A silently-logged reset email would look like a
 *       working system while no user ever receives a link.</li>
 *   <li>Any other provider value → startup fails naming the value
 *       and the two valid ones.</li>
 *   <li>The base URL must be an absolute {@code http(s)} URL for
 *       either provider — a bad base URL would otherwise produce
 *       broken links in every email (or in the invitation response)
 *       with no error anywhere.</li>
 * </ul>
 * The selected provider is logged once at startup
 * ({@code MAIL_PROVIDER provider=…}) so an operator can tell from
 * the log which provider is active; SMTP credentials are never
 * logged (only the host is named).
 */
@Configuration
public class MailConfiguration {

    private static final Logger log = LoggerFactory.getLogger(MailConfiguration.class);

    @Bean
    public MailProvider mailProvider(MailProperties properties) {
        String baseUrl = properties.getBaseUrl();
        validateBaseUrl(baseUrl);
        String provider = properties.getProvider() == null ? "log" : properties.getProvider().trim();
        if (provider.equalsIgnoreCase("log")) {
            log.info("MAIL_PROVIDER provider=log base_url={} (emails are recorded in the log, not sent)", baseUrl);
            return new LoggingMailProvider();
        }
        if (provider.equalsIgnoreCase("smtp")) {
            return smtpProvider(properties);
        }
        throw new IllegalStateException(
            "Invalid ledgerflow.mail.provider '" + provider + "' (expected 'log' or 'smtp')");
    }

    private MailProvider smtpProvider(MailProperties properties) {
        MailProperties.Smtp smtp = properties.getSmtp();
        List<String> missing = new ArrayList<>();
        if (smtp.getHost() == null || smtp.getHost().isBlank()) missing.add("ledgerflow.mail.smtp.host");
        if (smtp.getUsername() == null || smtp.getUsername().isBlank()) missing.add("ledgerflow.mail.smtp.username");
        if (smtp.getPassword() == null || smtp.getPassword().isBlank()) missing.add("ledgerflow.mail.smtp.password");
        if (smtp.getFrom() == null || smtp.getFrom().isBlank()) missing.add("ledgerflow.mail.smtp.from");
        if (smtp.getPort() < 1 || smtp.getPort() > 65535) {
            missing.add("ledgerflow.mail.smtp.port (must be 1-65535, was " + smtp.getPort() + ")");
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                "ledgerflow.mail.provider=smtp but the SMTP configuration is incomplete; missing: "
                    + String.join(", ", missing)
                    + ". Set them via environment variables (LEDGERFLOW_MAIL_SMTP_HOST, "
                    + "LEDGERFLOW_MAIL_SMTP_USERNAME, LEDGERFLOW_MAIL_SMTP_PASSWORD, "
                    + "LEDGERFLOW_MAIL_SMTP_FROM, LEDGERFLOW_MAIL_SMTP_PORT) — never commit credentials.");
        }
        JavaMailSenderImpl sender = createSender(smtp);
        log.info("MAIL_PROVIDER provider=smtp host={} port={} tls={} base_url={}",
            smtp.getHost(), smtp.getPort(), smtp.isTls(), properties.getBaseUrl());
        return new SmtpMailProvider(sender, smtp.getFrom());
    }

    /**
     * Build the transport for the SMTP provider. Package-private for
     * {@code MailConfigurationTest}: the hostname-verification property
     * below is a security control (see below) and the test asserts it
     * is set on the sender that is actually used.
     *
     * <p>GHSA-9wxp-w4px-32vh (Spring Boot mail auto-configuration did
     * not enable SSL hostname verification): the advisory itself says
     * applications that set {@code mail.smtp.ssl.checkserveridentity}
     * are not affected. This sender is built by hand here — NOT by
     * Boot's auto-configuration (excluded in
     * {@code LedgerFlowApplication}, so no second, unhardened sender
     * exists to be picked up by mistake) — and sets
     * {@code mail.smtp.ssl.checkserveridentity=true} whenever TLS is
     * on, so a STARTTLS peer presenting a valid certificate for a
     * different host is rejected. With {@code tls=false} there is no
     * TLS to verify, and the property is not set (that mode is for a
     * local/dev server only — never for production).
     */
    static JavaMailSenderImpl createSender(MailProperties.Smtp smtp) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(smtp.getHost());
        sender.setPort(smtp.getPort());
        sender.setUsername(smtp.getUsername());
        sender.setPassword(smtp.getPassword());
        Properties props = sender.getJavaMailProperties();
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.starttls.enable", String.valueOf(smtp.isTls()));
        if (smtp.isTls()) {
            props.put("mail.smtp.ssl.checkserveridentity", "true");
        }
        // No mail.smtp.ssl.enable: STARTTLS (port 587) is the TLS mode
        // for this provider. tls=false is for a local/dev SMTP server
        // without TLS only — never for production (see MailProperties).
        return sender;
    }

    private void validateBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("ledgerflow.mail.base-url is required (it builds the links in reset/invitation emails)");
        }
        URI uri;
        try {
            uri = URI.create(baseUrl.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                "Invalid ledgerflow.mail.base-url '" + baseUrl + "' (must be an absolute http(s) URL)");
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme) || uri.getHost() == null) {
            throw new IllegalStateException(
                "Invalid ledgerflow.mail.base-url '" + baseUrl + "' (must be an absolute http(s) URL)");
        }
    }
}
