package com.ledgerflow.mail;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The log provider's token rule: a send is recorded
 * as metadata only — recipient, subject, template name. The body
 * carries a link with a bearer token, so the token must never appear
 * in the captured log output.
 */
class LoggingMailProviderTest {

    @Test
    void sendLogsMetadataOnlyAndNeverTheTokenOrLink() {
        Logger logger = (Logger) LoggerFactory.getLogger(LoggingMailProvider.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            String token = "RESET-TOKEN-MUST-NOT-LEAK-12345";
            new LoggingMailProvider().send(new MailProvider.EmailMessage(
                "operator@ledgerflow.demo",
                "Reset your LedgerFlow password",
                "password-reset",
                "Reset your password here:\nhttps://ledgerflow.antideploy.app/login.html?token=" + token));
        } finally {
            logger.detachAppender(appender);
        }
        assertEquals(1, appender.list.size(), "one MAIL_SEND line per send");
        String logged = appender.list.get(0).getFormattedMessage();
        assertTrue(logged.contains("MAIL_SEND"), "line is the MAIL_SEND record");
        assertTrue(logged.contains("password-reset"), "template name is recorded");
        assertTrue(logged.contains("operator@ledgerflow.demo"), "recipient is recorded");
        assertTrue(logged.contains("Reset your LedgerFlow password"), "subject is recorded");
        assertFalse(logged.contains("RESET-TOKEN-MUST-NOT-LEAK-12345"),
            "the reset token must never appear in log output");
        assertFalse(logged.contains("login.html?token="),
            "the link carrying the token must never appear in log output");
    }

    @Test
    void sendLogsInvitationMetadataToo() {
        Logger logger = (Logger) LoggerFactory.getLogger(LoggingMailProvider.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            new LoggingMailProvider().send(new MailProvider.EmailMessage(
                "new@example.com", "You've been invited to LedgerFlow", "invitation",
                "Accept here:\nhttps://ledgerflow.antideploy.app/login.html?invite=INVITE-TOKEN-SECRET"));
        } finally {
            logger.detachAppender(appender);
        }
        assertEquals(1, appender.list.size());
        String logged = appender.list.get(0).getFormattedMessage();
        assertTrue(logged.contains("invitation"));
        assertTrue(logged.contains("new@example.com"));
        assertFalse(logged.contains("INVITE-TOKEN-SECRET"));
    }
}
