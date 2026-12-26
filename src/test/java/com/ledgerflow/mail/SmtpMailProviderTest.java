package com.ledgerflow.mail;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** SMTP provider: no real SMTP send in tests — the transport is mocked. */
class SmtpMailProviderTest {

    private JavaMailSender senderReturning(MimeMessage mime) {
        JavaMailSender sender = mock(JavaMailSender.class);
        when(sender.createMimeMessage()).thenReturn(mime);
        return sender;
    }

    @Test
    void sendBuildsMimeMessageWithFromToSubjectAndBody() throws Exception {
        MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()));
        JavaMailSender sender = senderReturning(mime);
        SmtpMailProvider provider = new SmtpMailProvider(sender, "noreply@ledgerflow.app");
        provider.send(new MailProvider.EmailMessage(
            "operator@ledgerflow.demo", "Reset your LedgerFlow password", "password-reset",
            "Reset here:\nhttps://ledgerflow.antideploy.app/login.html?token=tok-123"));
        verify(sender).send(mime);
        assertEquals("noreply@ledgerflow.app", mime.getFrom()[0].toString());
        assertEquals("operator@ledgerflow.demo", mime.getRecipients(MimeMessage.RecipientType.TO)[0].toString());
        assertEquals("Reset your LedgerFlow password", mime.getSubject());
        assertTrue(mime.getContent().toString().contains("login.html?token=tok-123"),
            "the body handed to the transport carries the reset link");
    }

    @Test
    void sendPropagatesTransportFailuresToTheCaller() {
        MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()));
        JavaMailSender sender = senderReturning(mime);
        org.mockito.Mockito.doThrow(new org.springframework.mail.MailSendException("SMTP down"))
            .when(sender).send(any(MimeMessage.class));
        SmtpMailProvider provider = new SmtpMailProvider(sender, "noreply@ledgerflow.app");
        assertThrows(org.springframework.mail.MailException.class, () ->
            provider.send(new MailProvider.EmailMessage(
                "a@b.example", "s", "password-reset", "body")));
    }

    @Test
    void constructorRejectsBlankFromAddress() {
        assertThrows(IllegalArgumentException.class, () ->
            new SmtpMailProvider(mock(JavaMailSender.class), "  "));
    }
}
