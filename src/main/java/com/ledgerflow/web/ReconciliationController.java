package com.ledgerflow.web;

import com.ledgerflow.domain.ExceptionStatus;
import com.ledgerflow.dto.Dtos.PageResponse;
import com.ledgerflow.dto.Dtos.ReconciliationExceptionResponse;
import com.ledgerflow.dto.Dtos.ReconciliationImportResponse;
import com.ledgerflow.dto.Dtos.ResolveExceptionRequest;
import com.ledgerflow.security.ApiRateLimiter;
import com.ledgerflow.service.AuditService;
import com.ledgerflow.service.ReconciliationService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/reconciliation")
public class ReconciliationController {

    private final ReconciliationService reconciliationService;
    private final ApiRateLimiter rateLimiter;

    public ReconciliationController(ReconciliationService reconciliationService,
                                    ApiRateLimiter rateLimiter) {
        this.reconciliationService = reconciliationService;
        this.rateLimiter = rateLimiter;
    }

    /** Import a statement CSV. Re-importing the same file returns the original import.
     *  Phase 3: the upload stream is passed through, never {@code getBytes()} —
     *  the whole file is never held in heap (audit PERFORMANCE §7). */
    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/imports")
    public ResponseEntity<ReconciliationImportResponse> importStatement(
            @RequestParam("file") MultipartFile file) throws IOException {
        if (file.isEmpty()) {
            throw com.ledgerflow.exception.ApiException.badRequest("Uploaded file is empty");
        }
        rateLimiter.checkUpload(AuditService.currentActor());
        String fileName = file.getOriginalFilename() == null ? "statement.csv" : file.getOriginalFilename();
        // Path-traversal guard: only the base name is ever stored.
        fileName = java.nio.file.Paths.get(fileName).getFileName().toString();
        ReconciliationImportResponse response = reconciliationService.importStatement(
            file.getInputStream(), fileName, AuditService.currentActor());
        return ResponseEntity.status(response.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(response);
    }

    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/imports/{id}")
    public ReconciliationImportResponse getImport(@PathVariable UUID id) {
        return reconciliationService.getImport(id);
    }

    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/exceptions")
    public PageResponse<ReconciliationExceptionResponse> listExceptions(
            @RequestParam(required = false) ExceptionStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        rateLimiter.checkList(AuditService.currentActor(), "exceptions");
        return reconciliationService.listExceptions(status, Pagination.of(page, size));
    }

    /** Exception resolution is an operator write: the auditor role is read-only. */
    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/exceptions/{id}/resolve")
    public ReconciliationExceptionResponse resolve(@PathVariable UUID id,
            @Valid @RequestBody ResolveExceptionRequest req) {
        return reconciliationService.resolveException(id, req, AuditService.currentActor());
    }
}
