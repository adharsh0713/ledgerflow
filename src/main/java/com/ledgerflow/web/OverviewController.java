package com.ledgerflow.web;

import com.ledgerflow.dto.Dtos.OverviewAggregatesResponse;
import com.ledgerflow.security.ApiRateLimiter;
import com.ledgerflow.service.AuditService;
import com.ledgerflow.service.OverviewService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Overview aggregates : server-side counts and
 * balances for the console overview, computed over the whole scope
 * by aggregate queries. Merchant viewers are scoped to their
 * assigned merchants in the service, exactly as on the payments
 * list; see OverviewService for the field definitions.
 */
@RestController
@RequestMapping("/api/v1/overview")
public class OverviewController {

    private final OverviewService overviewService;
    private final ApiRateLimiter rateLimiter;

    public OverviewController(OverviewService overviewService, ApiRateLimiter rateLimiter) {
        this.overviewService = overviewService;
        this.rateLimiter = rateLimiter;
    }

    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/aggregates")
    public OverviewAggregatesResponse aggregates(
            @RequestParam(required = false) UUID merchantId) {
        rateLimiter.checkList(AuditService.currentActor(), "overview-aggregates");
        return overviewService.aggregates(merchantId);
    }
}
