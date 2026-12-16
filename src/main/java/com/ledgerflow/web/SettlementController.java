package com.ledgerflow.web;

import com.ledgerflow.dto.Dtos.CreateSettlementRequest;
import com.ledgerflow.dto.Dtos.SettlementResponse;
import com.ledgerflow.service.SettlementService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/settlements")
public class SettlementController {

    private final SettlementService settlementService;

    public SettlementController(SettlementService settlementService) {
        this.settlementService = settlementService;
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping
    public ResponseEntity<SettlementResponse> create(
            @Valid @RequestBody CreateSettlementRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(settlementService.createSettlement(req, idempotencyKey));
    }

    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/{id}")
    public SettlementResponse get(@PathVariable UUID id) {
        return settlementService.getSettlement(id);
    }
}
