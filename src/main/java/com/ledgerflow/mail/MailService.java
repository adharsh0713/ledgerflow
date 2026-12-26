package com.ledgerflow.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * The single call site for outbound email. Builds
 * the console links and the message bodies, then hands them to the
 * configured {@link MailProvider}.
 *
 * <p>Links point at the real console pages, matching what
 * {@code login.html} actually reads: a reset link is
 * {@code {baseUrl}/login.html?token=<token>} and an invitation link
 * is {@code {baseUrl}/login.html?invite=<token>}. (The old
 * {@code /accept-invitation/<token>} path returned in
 * {@code InvitationCreated.acceptUrl} was never a route the console
 * served, so it is now the same working console URL — see
 * {@code TenantAdminService} and {@code docs/API.md}.)
 *
 * <p><b>Sending is best-effort, by design.</b> If the provider throws,
 * this class logs {@code MAIL_SEND_FAILED} at ERROR (template and
 * recipient only — never the body or the token) and returns normally.
 * Rationale, recorded rather than assumed:
 * <ul>
 *   <li>Forgot-password MUST always return 200 whether or not the
 *       account exists (no account-existence leak). Failing the
 *       request when the mail server is down would both leak
 *       existence (unknown emails never touch the mail path) and
 *       turn a notification failure into an auth failure.</li>
 *   <li>An invitation's durable record is the invitation row, and
 *       the invite response already carries the accept link, so the
 *       inviter can still deliver it by hand (or resend) when mail
 *       is down. Failing the invite would roll the invitation back
 *       and lose that fallback.</li>
 *   <li>Misconfiguration is not silent: {@link MailConfiguration}
 *       fails fast at startup when {@code provider=smtp} is missing
 *       a setting, so a runtime failure here is a transient
 *       transport failure, not a config error.</li>
 * </ul>
 * The {@code MAIL_SEND_FAILED} line is the operator's signal that a
 * user did not get their email — see the runbook in
 * {@code docs/OPERATIONS.md}.
 */
@Service
public class MailService {

    private static final Logger log = LoggerFactory.getLogger(MailService.class);

    public static final String PASSWORD_RESET_TEMPLATE = "password-reset";
    public static final String INVITATION_TEMPLATE = "invitation";

    private final MailProvider provider;
    private final String baseUrl;

    public MailService(MailProvider provider, MailProperties properties) {
        if (provider == null) throw new IllegalArgumentException("MailProvider is required");
        if (properties == null || properties.getBaseUrl() == null || properties.getBaseUrl().isBlank()) {
            throw new IllegalArgumentException("ledgerflow.mail.base-url is required");
        }
        this.provider = provider;
        this.baseUrl = stripTrailingSlash(properties.getBaseUrl());
    }

    /** Console reset link for a raw (unhashed) reset token. */
    public String passwordResetLink(String rawToken) {
        return baseUrl + "/login.html?token=" + urlEncode(rawToken);
    }

    /** Console invitation-accept link for a raw (unhashed) invitation token. */
    public String invitationAcceptLink(String rawToken) {
        return baseUrl + "/login.html?invite=" + urlEncode(rawToken);
    }

    /** Send the password-reset email for an existing user. Best-effort: never throws. */
    public void sendPasswordResetEmail(String to, String rawToken) {
        String link = passwordResetLink(rawToken);
        String body = "You asked to reset your LedgerFlow password.\n\n"
            + "Reset your password here:\n" + link + "\n\n"
            + "The link works once and expires in 1 hour. If you did not ask for this, ignore this email — your password has not changed.";
        sendBestEffort(new MailProvider.EmailMessage(to, "Reset your LedgerFlow password",
            PASSWORD_RESET_TEMPLATE, body));
    }

    /** Send the invitation email for a newly created (or resent) invitation. Best-effort: never throws. */
    public void sendInvitationEmail(String to, String rawToken) {
        String link = invitationAcceptLink(rawToken);
        String body = "You have been invited to join LedgerFlow.\n\n"
            + "Accept your invitation here:\n" + link + "\n\n"
            + "The link works once and expires in 7 days. If you were not expecting this invitation, ignore this email.";
        sendBestEffort(new MailProvider.EmailMessage(to, "You've been invited to LedgerFlow",
            INVITATION_TEMPLATE, body));
    }

    private void sendBestEffort(MailProvider.EmailMessage message) {
        try {
            provider.send(message);
        } catch (RuntimeException e) {
            // Never the body: it contains the link with the token.
            // The exception message is the transport's (SMTP reply),
            // which cannot contain the token — the token is only ever
            // in the message body, never in a server reply — but log
            // only the exception class anyway: the class is enough to
            // tell auth failure from connection failure, and a token
            // can never leak through a class name.
            log.error("MAIL_SEND_FAILED template={} to={} error={}",
                message.template(), message.to(), e.getClass().getSimpleName());
        }
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
