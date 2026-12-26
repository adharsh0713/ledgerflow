package com.ledgerflow.mail;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code ledgerflow.mail.*} (application.yml, the email provider).
 *
 * <p>Every value is bound from the environment as well as from
 * {@code application.yml} (Spring relaxed binding, e.g.
 * {@code LEDGERFLOW_MAIL_SMTP_HOST} → {@code smtp.host}). No SMTP
 * credential is ever hard-coded or committed — the yml defaults for
 * host/username/password/from are empty, and {@link MailConfiguration}
 * refuses to start with {@code provider=smtp} unless they are all
 * supplied.
 */
@ConfigurationProperties(prefix = "ledgerflow.mail")
public class MailProperties {

    /** {@code log} (default) or {@code smtp}. */
    private String provider = "log";

    /**
     * Base URL of the console, used to build the links in emails.
     * Default is the live deployment; a local run that wants working
     * links sets e.g. {@code http://localhost:8080}.
     */
    private String baseUrl = "https://ledgerflow.antideploy.app";

    private final Smtp smtp = new Smtp();

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public Smtp getSmtp() {
        return smtp;
    }

    public static class Smtp {
        private String host = "";
        private int port = 587;
        private String username = "";
        private String password = "";
        private String from = "";
        /** STARTTLS on/off. {@code true} by default; set {@code false} only for a local/dev SMTP server without TLS — never for production. */
        private boolean tls = true;

        public String getHost() {
            return host;
        }

        public void setHost(String host) {
            this.host = host;
        }

        public int getPort() {
            return port;
        }

        public void setPort(int port) {
            this.port = port;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public String getFrom() {
            return from;
        }

        public void setFrom(String from) {
            this.from = from;
        }

        public boolean isTls() {
            return tls;
        }

        public void setTls(boolean tls) {
            this.tls = tls;
        }
    }
}
