package com.ledgerflow.web;

import com.ledgerflow.dto.Dtos.CreateMerchantRequest;
import com.ledgerflow.dto.Dtos.MerchantLedgerResponse;
import com.ledgerflow.dto.Dtos.MerchantResponse;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.service.LedgerService;
import com.ledgerflow.service.MerchantService;
import jakarta.validation.Valid;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/merchants")
public class MerchantController {

    private final MerchantService merchantService;
    private final LedgerService ledgerService;

    public MerchantController(MerchantService merchantService, LedgerService ledgerService) {
        this.merchantService = merchantService;
        this.ledgerService = ledgerService;
    }

    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping
    public ResponseEntity<MerchantResponse> create(@Valid @RequestBody CreateMerchantRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(merchantService.create(req));
    }

    /** Merchant metadata update (name/email/status) for tenant admins. */
    @PreAuthorize("hasRole('OPERATOR')")
    @PatchMapping("/{id}")
    public MerchantResponse update(@PathVariable UUID id,
                                   @RequestBody java.util.Map<String, String> body) {
        return merchantService.update(id, body.get("name"), body.get("email"), body.get("status"));
    }

    /** Paginated merchant list (read: any authenticated role), same shape as the payments list. */
    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping
    public PageResponse<MerchantResponse> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return merchantService.list(PageRequest.of(page, size));
    }

    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/{id}")
    public MerchantResponse get(@PathVariable UUID id) {
        return merchantService.get(id);
    }

    /** Merchant ledger: payable balance + every journal entry for this merchant's payments. */
    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/{id}/ledger")
    public MerchantLedgerResponse ledger(@PathVariable UUID id) {
        merchantService.getOrThrow(id);
        return ledgerService.merchantLedger(id);
    }
}
