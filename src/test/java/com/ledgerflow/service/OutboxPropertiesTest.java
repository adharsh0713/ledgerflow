package com.ledgerflow.service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Review finding (Minor 4): the outbox worker's own configuration had
 * no bounds — batch-size 0 silently neutered the worker while
 * enabled=true and the startup line logged normally. Binding must fail
 * fast on out-of-range values, matching MailConfiguration's fail-fast
 * pattern. Red-green: on the old code (no annotations) the context
 * starts fine with batch-size 0, so the failure assertion fails.
 */
class OutboxPropertiesTest {

    @Configuration
    @EnableConfigurationProperties(OutboxProperties.class)
    static class TestConfig {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withUserConfiguration(TestConfig.class);

    /** The field name sits in the nested BindException, not the top-level message. */
    private static boolean causedByField(Throwable t, String field) {
        while (t != null) {
            if (String.valueOf(t.getMessage()).contains(field)) return true;
            t = t.getCause();
        }
        return false;
    }

    @Test
    void zeroBatchSizeFailsStartup() {
        runner.withPropertyValues("ledgerflow.outbox.batch-size=0")
            .run(ctx -> {
                assertNotNull(ctx.getStartupFailure(),
                    "batch-size 0 must fail binding, not silently neuter the worker");
                assertTrue(causedByField(ctx.getStartupFailure(), "batchSize"),
                    String.valueOf(ctx.getStartupFailure()));
            });
    }

    @Test
    void negativeBatchSizeFailsStartup() {
        runner.withPropertyValues("ledgerflow.outbox.batch-size=-5")
            .run(ctx -> assertNotNull(ctx.getStartupFailure(),
                "a negative batch-size must fail binding"));
    }

    @Test
    void zeroPollIntervalFailsStartup() {
        runner.withPropertyValues("ledgerflow.outbox.poll-interval-ms=0")
            .run(ctx -> {
                assertNotNull(ctx.getStartupFailure(),
                    "poll-interval-ms 0 must fail binding, not spin the scheduler");
                assertTrue(causedByField(ctx.getStartupFailure(), "pollIntervalMs"),
                    String.valueOf(ctx.getStartupFailure()));
            });
    }

    @Test
    void defaultsBind() {
        runner.run(ctx -> {
            assertTrue(ctx.getStartupFailure() == null, "defaults must bind cleanly");
            OutboxProperties props = ctx.getBean(OutboxProperties.class);
            assertEquals(20, props.batchSize());
            assertEquals(30000L, props.pollIntervalMs());
            assertTrue(props.enabled());
        });
    }
}
