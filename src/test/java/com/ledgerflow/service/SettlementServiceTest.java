package com.ledgerflow.service;

import com.ledgerflow.domain.Merchant;
import com.ledgerflow.domain.SettlementBatch;
import com.ledgerflow.dto.Dtos.SettlementResponse;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.MerchantRepository;
import com.ledgerflow.repository.PaymentRepository;
import com.ledgerflow.repository.SettlementBatchRepository;
import com.ledgerflow.security.AuthorizationService;
import com.ledgerflow.security.MerchantScopeService;
import com.ledgerflow.security.TenantContextResolver;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Bug 2: the console lookup accepts the human-readable batch
 * reference (STL-...) as well as the UUID — the UI never shows a
 * full UUID, so a UUID-only lookup was unusable, and a batch ref
 * used to 500 (the controller's @PathVariable UUID conversion
 * failure fell into the catch-all handler).
 */
class SettlementServiceTest {

    private static final UUID TENANT_ID = UUID.randomUUID();
    private static final UUID MERCHANT_ID = UUID.randomUUID();
    private static final UUID BATCH_ID = UUID.randomUUID();
    private static final String BATCH_REF = "STL-2026-12-01-EF3549C4";

    private SettlementBatch batch() {
        Merchant merchant = new Merchant();
        merchant.setId(MERCHANT_ID);
        SettlementBatch b = new SettlementBatch();
        b.setId(BATCH_ID);
        b.setBatchRef(BATCH_REF);
        b.setMerchant(merchant);
        b.setPeriodStart(LocalDate.of(2026, 12, 1));
        b.setPeriodEnd(LocalDate.of(2026, 12, 7));
        b.setGrossAmountPaise(50000);
        b.setFeeAmountPaise(1000);
        b.setRefundAmountPaise(0);
        b.setNetPayablePaise(49000);
        b.setItemCount(1);
        return b;
    }

    private SettlementService service(SettlementBatchRepository batches) {
        TenantContextResolver resolver = mock(TenantContextResolver.class);
        when(resolver.resolveTenantId()).thenReturn(TENANT_ID);
        return new SettlementService(batches,
            mock(com.ledgerflow.repository.PayoutAttemptRepository.class),
            mock(PaymentRepository.class), mock(MerchantRepository.class),
            mock(MerchantService.class), mock(LedgerService.class),
            mock(IdempotencyService.class), mock(AuditService.class),
            mock(OutboxService.class), resolver,
            mock(AuthorizationService.class), mock(MerchantScopeService.class));
    }

    @Test
    void getSettlementByBatchRefResolves() {
        SettlementBatchRepository batches = mock(SettlementBatchRepository.class);
        when(batches.findByTenantIdAndBatchRef(TENANT_ID, BATCH_REF))
            .thenReturn(Optional.of(batch()));

        SettlementResponse response = service(batches).getSettlement(BATCH_REF);

        assertEquals(BATCH_ID, response.id());
        assertEquals(BATCH_REF, response.batchRef());
        assertEquals(MERCHANT_ID, response.merchantId());
        verify(batches, never()).findByTenantIdAndId(any(), any());
    }

    @Test
    void getSettlementByUuidStillWorks() {
        SettlementBatchRepository batches = mock(SettlementBatchRepository.class);
        when(batches.findByTenantIdAndId(TENANT_ID, BATCH_ID))
            .thenReturn(Optional.of(batch()));

        SettlementResponse response = service(batches).getSettlement(BATCH_ID.toString());

        assertEquals(BATCH_ID, response.id());
        assertEquals(BATCH_REF, response.batchRef());
        verify(batches, never()).findByTenantIdAndBatchRef(any(), any());
    }

    @Test
    void getSettlementUnknownRefIs404Not500() {
        SettlementBatchRepository batches = mock(SettlementBatchRepository.class);
        when(batches.findByTenantIdAndBatchRef(TENANT_ID, "STL-2026-12-01-XXXXXX"))
            .thenReturn(Optional.empty());

        ApiException ex = assertThrows(ApiException.class,
            () -> service(batches).getSettlement("STL-2026-12-01-XXXXXX"));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
        assertEquals("Settlement batch STL-2026-12-01-XXXXXX not found", ex.getMessage());
    }

    @Test
    void getSettlementUnknownUuidIs404() {
        UUID unknown = UUID.randomUUID();
        SettlementBatchRepository batches = mock(SettlementBatchRepository.class);
        when(batches.findByTenantIdAndId(TENANT_ID, unknown)).thenReturn(Optional.empty());

        ApiException ex = assertThrows(ApiException.class,
            () -> service(batches).getSettlement(unknown.toString()));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
        verify(batches, never()).findByTenantIdAndBatchRef(any(), any());
    }
}
