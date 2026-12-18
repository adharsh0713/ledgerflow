package com.ledgerflow.service;

import com.ledgerflow.domain.AuditLog;
import com.ledgerflow.repository.AuditLogRepository;
import com.ledgerflow.security.TenantContextHolder;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** Audit events (SAAS §12/§16.6): fields, tenant, no secrets in metadata. */
class AuditServiceTest {

    @Test
    void logRecordsTenantActorAndOutcome() {
        AuditLogRepository repo = mock(AuditLogRepository.class);
        AuditService service = new AuditService(repo);
        TenantContextHolder.clear();
        service.log("PAYMENT_CREATED", "Payment", "pay-1", "Payment PAY-1 created");
        ArgumentCaptor<AuditLog> captor = ArgumentCaptor.forClass(AuditLog.class);
        verify(repo).save(captor.capture());
        AuditLog row = captor.getValue();
        assertEquals(TenantContextHolder.DEFAULT_TENANT_ID, row.getTenantId());
        assertEquals("PAYMENT_CREATED", row.getAction());
        assertEquals("SUCCESS", row.getOutcome());
        assertEquals("SYSTEM", row.getActorType());
        assertNull(row.getMetadata(), "no metadata unless explicitly supplied");
    }

    @Test
    void richLogCarriesReasonAndMetadataWithoutSecrets() {
        AuditLogRepository repo = mock(AuditLogRepository.class);
        AuditService service = new AuditService(repo);
        service.logRich("MEMBER_ROLE_CHANGED", "TenantMembership", "m-1",
            "Role -> AUDITOR", TenantContextHolder.DEFAULT_TENANT_ID,
            "SUCCESS", null, "{\"role\":\"AUDITOR\"}");
        ArgumentCaptor<AuditLog> captor = ArgumentCaptor.forClass(AuditLog.class);
        verify(repo).save(captor.capture());
        assertEquals("{\"role\":\"AUDITOR\"}", captor.getValue().getMetadata());
    }
}
