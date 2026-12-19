package com.ledgerflow.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * The one clock the application uses for business time (reliability §7).
 * Services take this bean instead of calling {@code Instant.now()} /
 * {@code LocalDate.now()} inline, so tests can fix time (a fixed Clock
 * bean in a test configuration) and production never depends on
 * server-local time. Entity audit timestamps in {@code BaseEntity} still
 * use {@code Instant.now()} — JPA lifecycle callbacks have no injection
 * point — but no business decision reads them.
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
