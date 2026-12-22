package com.ledgerflow.web;

import com.ledgerflow.exception.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Statement-upload gates (Phase 5, matrix "File upload"). */
class ReconciliationUploadValidationTest {

    @Test
    void csvExtensionIsAccepted() {
        ReconciliationController.validateStatementUpload("statement.csv", "text/csv");
        ReconciliationController.validateStatementUpload("STMT.CSV", "application/vnd.ms-excel");
        ReconciliationController.validateStatementUpload("statement.csv", null);
        ReconciliationController.validateStatementUpload("statement.csv", "text/csv; charset=UTF-8");
    }

    @Test
    void nonCsvExtensionIs415() {
        ApiException ex = assertThrows(ApiException.class,
            () -> ReconciliationController.validateStatementUpload("statement.xlsx", "text/csv"));
        assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, ex.getStatus());
        assertEquals("UNSUPPORTED_MEDIA_TYPE", ex.getCode());
        assertThrows(ApiException.class,
            () -> ReconciliationController.validateStatementUpload("statement", "text/csv"));
        assertThrows(ApiException.class,
            () -> ReconciliationController.validateStatementUpload("statement.csv.exe", "text/csv"));
    }

    @Test
    void disallowedContentTypeIs415() {
        ApiException ex = assertThrows(ApiException.class,
            () -> ReconciliationController.validateStatementUpload(
                "statement.csv", "application/x-msdownload"));
        assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, ex.getStatus());
        assertThrows(ApiException.class,
            () -> ReconciliationController.validateStatementUpload("statement.csv", "image/png"));
    }
}
