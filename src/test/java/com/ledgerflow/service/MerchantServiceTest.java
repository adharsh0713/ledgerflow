package com.ledgerflow.service;

import com.ledgerflow.domain.Merchant;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.repository.MerchantRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Merchant list returns the same PageResponse shape as the payments list. */
class MerchantServiceTest {

    @Test
    void listReturnsPageResponseWithMerchantFields() {
        Merchant merchant = new Merchant();
        merchant.setId(UUID.randomUUID());
        merchant.setMerchantCode("ACME-RETAIL");
        merchant.setName("Acme Retail");
        merchant.setEmail("ops@acme.example");
        merchant.setStatus("ACTIVE");
        merchant.setCreatedAt(Instant.parse("2026-12-06T00:00:00Z"));

        MerchantRepository repo = mock(MerchantRepository.class);
        UUID tenantId = UUID.randomUUID();
        when(repo.findByTenantId(tenantId, PageRequest.of(0, 20)))
            .thenReturn(new PageImpl<>(List.of(merchant), PageRequest.of(0, 20), 1));

        com.ledgerflow.security.TenantContextResolver resolver =
            mock(com.ledgerflow.security.TenantContextResolver.class);
        when(resolver.resolveTenantId()).thenReturn(tenantId);
        com.ledgerflow.security.MerchantScopeService scope =
            mock(com.ledgerflow.security.MerchantScopeService.class);
        when(scope.assignedMerchantIds(tenantId)).thenReturn(null);

        MerchantService service = new MerchantService(repo, mock(AuditService.class),
            resolver,
            mock(com.ledgerflow.security.AuthorizationService.class),
            scope,
            mock(com.ledgerflow.repository.TenantEntitlementRepository.class));
        PageResponse<com.ledgerflow.dto.Dtos.MerchantResponse> page = service.list(PageRequest.of(0, 20));

        assertEquals(1, page.content().size());
        assertEquals("ACME-RETAIL", page.content().get(0).merchantCode());
        assertEquals(0, page.page());
        assertEquals(20, page.size());
        assertEquals(1, page.totalElements());
        assertEquals(1, page.totalPages());
    }
}
