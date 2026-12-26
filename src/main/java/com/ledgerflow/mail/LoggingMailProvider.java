package com.ledgerflow.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default mail provider: records that an email
 * would be sent, and sends nothing.
 *
 * <p><b>Token rule — read before touching this class.</b> The message
 * body contains a link carrying a bearer token (password-reset or
 * invitation). This provider logs ONLY metadata — recipient, subject,
 * template name — and never the body, the link, or the token. Do not
 * add the body to any log call here, even at DEBUG: a token in a log
 * line is a bearer credential in a log file, and the log file is
 * readable by anyone with log access. The rule is enforced by
 * {@code LoggingMailProviderTest}, which sends a message whose body
 * contains a token and asserts the token never appears in the
 * captured log output.
 *
 * <p>Not a Spring component: the single {@link MailProvider} bean is
 * created by {@link MailConfiguration}, which selects between this
 * class and {@link SmtpMailProvider} from the configured provider.
 */
public class LoggingMailProvider implements MailProvider {

    private static final Logger log = LoggerFactory.getLogger(LoggingMailProvider.class);

    @Override
    public void send(EmailMessage message) {
        // Metadata only: recipient, subject, template. NEVER message.textBody().
        log.info("MAIL_SEND template={} to={} subject={}",
            message.template(), message.to(), message.subject());
    }
}
