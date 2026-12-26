package com.ledgerflow;

import com.ledgerflow.mail.MailProperties;
import com.ledgerflow.service.OutboxProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * LedgerFlow - Merchant Settlement & Reconciliation Engine.
 * Simulated payment processor. Synthetic data only.
 * NOT a real payment gateway, NOT PCI DSS certified.
 *
 * MailSenderAutoConfiguration is excluded on purpose : the mail sender is built by hand in
 * {@code MailConfiguration} from {@code ledgerflow.mail.smtp.*},
 * with SSL hostname verification enabled (GHSA-9wxp-w4px-32vh —
 * Boot's auto-configuration does not enable it). Excluding it means
 * no second, unhardened sender exists for anything to pick up.
 */
@SpringBootApplication(exclude = MailSenderAutoConfiguration.class)
@EnableScheduling
@EnableConfigurationProperties({OutboxProperties.class, MailProperties.class})
public class LedgerFlowApplication {
    public static void main(String[] args) {
        applyDatabaseUrl();
        SpringApplication.run(LedgerFlowApplication.class, args);
    }

    /**
     * Platform databases (Antideploy) arrive as a single
     * {@code DATABASE_URL=postgres://user:pass@host:port/db} variable.
     * Convert it to the JDBC URL + username + password Spring expects.
     * Local runs keep working unchanged: an explicit {@code DB_URL}
     * (or the application.yml default) wins over {@code DATABASE_URL},
     * so a laptop pointed at its own Postgres is unaffected.
     */
    static void applyDatabaseUrl() {
        String databaseUrl = System.getenv("DATABASE_URL");
        String dbUrl = System.getenv("DB_URL");
        if (databaseUrl == null || databaseUrl.isBlank()) {
            return;
        }
        if (dbUrl != null && !dbUrl.isBlank()) {
            return;
        }
        try {
            URI uri = URI.create(databaseUrl);
            String user = null;
            String password = null;
            if (uri.getUserInfo() != null) {
                String[] parts = uri.getUserInfo().split(":", 2);
                user = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
                if (parts.length > 1) {
                    password = URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
                }
            }
            int port = uri.getPort() == -1 ? 5432 : uri.getPort();
            String jdbc = "jdbc:postgresql://" + uri.getHost() + ":" + port + uri.getPath();
            if (uri.getRawQuery() != null && !uri.getRawQuery().isBlank()) {
                jdbc += "?" + uri.getRawQuery();
            }
            System.setProperty("spring.datasource.url", jdbc);
            if (user != null) {
                System.setProperty("spring.datasource.username", user);
            }
            if (password != null) {
                System.setProperty("spring.datasource.password", password);
            }
        } catch (RuntimeException e) {
            // Fall through to application.yml defaults; boot will report
            // the real connection error if the database is unreachable.
        }
    }
}
