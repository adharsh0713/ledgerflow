package com.ledgerflow.service;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * {@code ledgerflow.outbox.*} (application.yml). The worker polls every
 * {@code poll-interval-ms} and claims at most {@code batch-size} events
 * per poll, across all tenants. {@code enabled=false} removes the
 * worker bean entirely; the test profile sets it so a Spring-context
 * test never claims events mid-test and breaks outbox-count assertions.
 *
 * <p>Bounds (review finding, Minor 4): {@code batch-size} and
 * {@code poll-interval-ms} must be at least 1 — a 0 batch size used to
 * silently neuter the worker while {@code enabled=true} and the
 * {@code OUTBOX_WORKER_STARTED} line still logged normally. Binding
 * now fails fast at startup, matching MailConfiguration's fail-fast
 * pattern for bad mail config.
 */
@Validated
@ConfigurationProperties(prefix = "ledgerflow.outbox")
public class OutboxProperties {

    private boolean enabled = true;
    @Min(1)
    private long pollIntervalMs = 30000;
    @Min(1)
    private int batchSize = 20;

    public boolean enabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long pollIntervalMs() {
        return pollIntervalMs;
    }

    public void setPollIntervalMs(long pollIntervalMs) {
        this.pollIntervalMs = pollIntervalMs;
    }

    public int batchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }
}
