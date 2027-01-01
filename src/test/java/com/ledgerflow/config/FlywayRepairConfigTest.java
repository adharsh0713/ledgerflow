package com.ledgerflow.config;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class FlywayRepairConfigTest {

    private final FlywayRepairConfig config = new FlywayRepairConfig();

    @Test
    void repairOffByDefaultOnlyMigrates() {
        Flyway flyway = mock(Flyway.class);

        config.flywayMigrationStrategy(false).migrate(flyway);

        verify(flyway, never()).repair();
        verify(flyway).migrate();
    }

    @Test
    void repairOnRepairsBeforeMigrate() {
        Flyway flyway = mock(Flyway.class);

        config.flywayMigrationStrategy(true).migrate(flyway);

        InOrder order = inOrder(flyway);
        order.verify(flyway).repair();
        order.verify(flyway).migrate();
    }
}
