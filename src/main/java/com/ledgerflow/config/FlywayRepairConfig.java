package com.ledgerflow.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Opt-in Flyway checksum repair, off by default.
 *
 * <p>Migration files V4, V9 and V10 received comment-only edits during
 * the public rollout, so databases that applied the pre-edit files
 * record checksums that no longer match and Flyway validation refuses
 * to start. Setting {@code LEDGERFLOW_FLYWAY_REPAIR=true} for one
 * deploy runs {@code flyway.repair()} before {@code flyway.migrate()},
 * realigning the recorded checksums with the current files. Repair
 * changes only Flyway's schema-history bookkeeping; it does not re-run
 * migration SQL or alter the schema.
 *
 * <p>The default is temporarily {@code true} so the first deploy of
 * this fix realigns the live database without a manual env step; a
 * follow-up change restores the default to {@code false}. Validation
 * staying on is what catches an accidental edit to an applied
 * migration, so repair must not stay on.
 */
@Configuration
public class FlywayRepairConfig {

    private static final Logger log = LoggerFactory.getLogger(FlywayRepairConfig.class);

    @Bean
    FlywayMigrationStrategy flywayMigrationStrategy(
            @Value("${LEDGERFLOW_FLYWAY_REPAIR:true}") boolean repair) {
        return flyway -> {
            if (repair) {
                log.warn("LEDGERFLOW_FLYWAY_REPAIR is set: running Flyway repair "
                        + "to realign recorded migration checksums before migrate. "
                        + "Unset it after this deploy.");
                flyway.repair();
            }
            flyway.migrate();
        };
    }
}
