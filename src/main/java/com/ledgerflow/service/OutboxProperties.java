package com.ledgerflow.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code ledgerflow.outbox.*} (application.yml). The worker polls every
 * {@code poll-interval-ms} and claims at most {@code batch-size} events
 * per poll, across all tenants. {@code enabled=false} removes the
 * worker bean entirely; the test profile sets it so a Spring-context
 * test never claims events mid-test and breaks outbox-count assertions.
 */
@ConfigurationProperties(prefix = "ledgerflow.outbox")
public class OutboxProperties {

    private boolean enabled = true;
    private long pollIntervalMs = 30000;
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
