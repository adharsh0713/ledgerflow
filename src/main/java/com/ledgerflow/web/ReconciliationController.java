package com.ledgerflow.web;

import com.ledgerflow.domain.ExceptionStatus;
import com.ledgerflow.dto.Dtos.CursorPageResponse;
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

    /**
     * Import a statement CSV. Re-importing the same file returns the original import.
     * Phase 3: the upload stream is passed through, never {@code getBytes()} —
     * the whole file is never held in heap (audit PERFORMANCE §7).
     * Phase 5: extension and MIME checks (matrix "File upload"). Only
     * {@code .csv} files are accepted; anything else is a 415. The
     * content-type allow-list is deliberately small but includes the
     * types browsers actually send for a .csv
     * ({@code text/csv}, {@code application/vnd.ms-excel},
     * {@code text/plain}, {@code application/csv}); a missing content
     * type is accepted (curl sends none) and the extension + the strict
     * whole-file schema validation in the service remain the real gates.
     * Size is bounded by the 20 MB multipart limit (application.yml),
     * which surfaces as a 413 via GlobalExceptionHandler.
     */
    @PreAuthorize("hasRole('OPERATOR')")
    @PostMapping("/imports")
    public ResponseEntity<ReconciliationImportResponse> importStatement(
            @RequestParam("file") MultipartFile file) throws IOException {
        if (file.isEmpty()) {
            throw com.ledgerflow.exception.ApiException.badRequest("Uploaded file is empty");
        }
        String fileName = file.getOriginalFilename() == null ? "statement.csv" : file.getOriginalFilename();
        // Path-traversal guard: only the base name is ever stored.
        fileName = java.nio.file.Paths.get(fileName).getFileName().toString();
        validateStatementUpload(fileName, file.getContentType());
        rateLimiter.checkUpload(AuditService.currentActor());
        ReconciliationImportResponse response = reconciliationService.importStatement(
            file.getInputStream(), fileName, AuditService.currentActor());
        return ResponseEntity.status(response.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(response);
    }

    /** Extension + MIME gate for statement uploads. Public for tests. */
    public static void validateStatementUpload(String fileName, String contentType) {
        String lower = fileName.toLowerCase(java.util.Locale.ROOT);
        if (!lower.endsWith(".csv")) {
            throw com.ledgerflow.exception.ApiException.unsupportedMediaType(
                "Only .csv statement files are accepted");
        }
        if (contentType != null && !ALLOWED_STATEMENT_CONTENT_TYPES.contains(
                contentType.toLowerCase(java.util.Locale.ROOT).split(";")[0].trim())) {
            throw com.ledgerflow.exception.ApiException.unsupportedMediaType(
                "Unsupported statement file content type: " + contentType);
        }
    }

    private static final java.util.Set<String> ALLOWED_STATEMENT_CONTENT_TYPES = java.util.Set.of(
        "text/csv", "application/csv", "text/plain",
        "application/vnd.ms-excel", "application/octet-stream");

    /**
     * Import list : newest first, keyset-paged
     * like the payments timeline. The coarse role gate matches the
     * import detail read; the service additionally requires
     * reconciliation.read, which merchant viewers do not hold —
     * imports are tenant-level, so a merchant viewer gets a 403
     * here exactly as on the detail read.
     */
    @PreAuthorize("hasAnyRole('OPERATOR', 'AUDITOR', 'MERCHANT_VIEWER')")
    @GetMapping("/imports")
    public CursorPageResponse<ReconciliationImportResponse> listImports(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int size) {
        rateLimiter.checkList(AuditService.currentActor(), "reconciliation-imports");
        return reconciliationService.listImports(status, cursor, size);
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
