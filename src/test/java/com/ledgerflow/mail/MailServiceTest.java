package com.ledgerflow.mail;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailSendException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** MailService facade: link building, templates, best-effort sends. */
class MailServiceTest {

    private MailProperties props() {
        MailProperties p = new MailProperties();
        // Trailing slash on purpose: links must still be built cleanly.
        p.setBaseUrl("https://ledgerflow.antideploy.app/");
        return p;
    }

    @Test
    void passwordResetEmailLinksToTheConsoleResetPage() {
        MailProvider provider = mock(MailProvider.class);
        MailService service = new MailService(provider, props());
        service.sendPasswordResetEmail("operator@ledgerflow.demo", "tok-abc");
        org.mockito.ArgumentCaptor<MailProvider.EmailMessage> captor =
            org.mockito.ArgumentCaptor.forClass(MailProvider.EmailMessage.class);
        verify(provider).send(captor.capture());
        MailProvider.EmailMessage message = captor.getValue();
        assertEquals("operator@ledgerflow.demo", message.to());
        assertEquals("password-reset", message.template());
        assertTrue(message.subject().contains("Reset"), message.subject());
        assertTrue(message.textBody().contains(
            "https://ledgerflow.antideploy.app/login.html?token=tok-abc"), message.textBody());
        assertFalse(message.textBody().contains("//login.html"),
            "a trailing slash on the base URL must not double the slash");
    }

    @Test
    void invitationEmailLinksToTheConsoleAcceptPage() {
        MailProvider provider = mock(MailProvider.class);
        MailService service = new MailService(provider, props());
        service.sendInvitationEmail("new@example.com", "invite-xyz");
        org.mockito.ArgumentCaptor<MailProvider.EmailMessage> captor =
            org.mockito.ArgumentCaptor.forClass(MailProvider.EmailMessage.class);
        verify(provider).send(captor.capture());
        MailProvider.EmailMessage message = captor.getValue();
        assertEquals("new@example.com", message.to());
        assertEquals("invitation", message.template());
        assertTrue(message.textBody().contains(
            "https://ledgerflow.antideploy.app/login.html?invite=invite-xyz"), message.textBody());
    }

    @Test
    void tokensAreUrlEncodedInLinks() {
        MailProvider provider = mock(MailProvider.class);
        MailService service = new MailService(provider, props());
        // Raw tokens are URL-safe Base64 in practice; encode anyway so
        // a future token alphabet cannot break the link.
        assertEquals("https://ledgerflow.antideploy.app/login.html?token=a%2Bb%2Fc%3D",
            service.passwordResetLink("a+b/c="));
        assertEquals("https://ledgerflow.antideploy.app/login.html?invite=a%2Bb%2Fc%3D",
            service.invitationAcceptLink("a+b/c="));
    }

    @Test
    void providerFailureIsLoggedAndNeverThrown() {
        Logger logger = (Logger) LoggerFactory.getLogger(MailService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MailProvider provider = mock(MailProvider.class);
            doThrow(new MailSendException("SMTP down")).when(provider).send(any());
            MailService service = new MailService(provider, props());
            // Must return normally: a mail failure cannot fail the
            // forgot-password / invitation request (see MailService).
            service.sendPasswordResetEmail("operator@ledgerflow.demo", "SECRET-TOKEN-999");
        } finally {
            logger.detachAppender(appender);
        }
        assertEquals(1, appender.list.size(), "one MAIL_SEND_FAILED line");
        String logged = appender.list.get(0).getFormattedMessage();
        assertTrue(logged.contains("MAIL_SEND_FAILED"), logged);
        assertTrue(logged.contains("password-reset"), logged);
        assertTrue(logged.contains("operator@ledgerflow.demo"), logged);
        assertFalse(logged.contains("SECRET-TOKEN-999"),
            "the failed-send line must not carry the token either");
    }
}
