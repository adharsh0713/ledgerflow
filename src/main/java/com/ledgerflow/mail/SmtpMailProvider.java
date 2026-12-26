package com.ledgerflow.mail;

import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;

/**
 * Real SMTP provider. Sends one plain-text email
 * per call through the supplied {@link JavaMailSender}.
 *
 * <p>All SMTP settings come from {@link MailProperties} (bound from
 * environment variables) and are validated by {@link MailConfiguration}
 * before this provider is ever constructed — this class holds no
 * credential and no default host. It logs nothing about the message:
 * the body contains a link carrying a bearer token, and a token in a
 * log line is a bearer credential in a log file. Delivery failures
 * surface as Spring's {@link MailException} (unchecked); the caller
 * ({@link MailService}) decides what a failure means for the request.
 *
 * <p>No real SMTP send happens in unit tests: tests pass a mocked
 * {@code JavaMailSender} and assert on the constructed
 * {@code MimeMessage}.
 */
public class SmtpMailProvider implements MailProvider {

    private final JavaMailSender mailSender;
    private final String from;

    public SmtpMailProvider(JavaMailSender mailSender, String from) {
        if (mailSender == null) throw new IllegalArgumentException("JavaMailSender is required");
        if (from == null || from.isBlank()) throw new IllegalArgumentException("ledgerflow.mail.smtp.from is required");
        this.mailSender = mailSender;
        this.from = from;
    }

    @Override
    public void send(EmailMessage message) {
        try {
            var mime = mailSender.createMimeMessage();
            var helper = new MimeMessageHelper(mime, false, "UTF-8");
            helper.setFrom(from);
            helper.setTo(message.to());
            helper.setSubject(message.subject());
            helper.setText(message.textBody(), false);
            mailSender.send(mime);
        } catch (MailException e) {
            throw e;
        } catch (Exception e) {
            // MimeMessageHelper throws checked MessagingException for
            // malformed addresses etc.; surface it as a MailException
            // so callers only ever handle one failure type.
            throw new org.springframework.mail.MailSendException("Failed to build email message", e);
        }
    }
}
