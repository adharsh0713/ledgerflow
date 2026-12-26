package com.ledgerflow.mail;

/**
 * Outbound email. v1 had no email provider at all:
 * password-reset tokens were issued but never emailed, and invitations
 * likewise — the only way to deliver a link was the admin console's
 * demo accept link.
 *
 * <p>A provider sends one {@link EmailMessage}. Two implementations
 * exist: {@link LoggingMailProvider} (the default — records that an
 * email would be sent) and {@link SmtpMailProvider} (real SMTP, only
 * when {@code ledgerflow.mail.provider=smtp}).
 *
 * <p>Token-handling rule (see also {@code docs/SECURITY.md}): the
 * message body legitimately contains a reset/invitation link with a
 * bearer token, so a provider MUST NEVER log the body, the link, or
 * the token. The log provider records only metadata (recipient,
 * subject, template name). The SMTP provider hands the body to the
 * mail transport and logs nothing about it. A failure to send is
 * reported to the caller as a runtime exception; {@link MailService}
 * (the only production caller) treats sending as best-effort and
 * never lets a mail failure change an API response — see its javadoc
 * for why.
 */
public interface MailProvider {

    /**
     * One outbound email. {@code template} is a stable name for the
     * kind of email ({@code "password-reset"} or {@code "invitation"});
     * it is safe to log. {@code textBody} may contain a link carrying
     * a bearer token — it is NEVER safe to log.
     */
    record EmailMessage(String to, String subject, String template, String textBody) {
        public EmailMessage {
            if (to == null || to.isBlank()) throw new IllegalArgumentException("Email recipient is required");
            if (subject == null || subject.isBlank()) throw new IllegalArgumentException("Email subject is required");
            if (template == null || template.isBlank()) throw new IllegalArgumentException("Email template is required");
            if (textBody == null || textBody.isBlank()) throw new IllegalArgumentException("Email body is required");
        }
    }

    /** Send one email. Throws a runtime exception on delivery failure. */
    void send(EmailMessage message);
}
