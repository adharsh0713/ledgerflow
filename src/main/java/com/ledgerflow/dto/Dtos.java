package com.ledgerflow.dto;

import com.ledgerflow.domain.Money;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Request / response DTOs. Controllers never accept entities directly:
 * this prevents mass-assignment of financial fields (status, balances,
 * settlementBatch, ...) by a client.
 */
public final class Dtos {

    private Dtos() {}

    public record CreateMerchantRequest(
        @NotBlank @Size(max = 64) String merchantCode,
        @NotBlank @Size(max = 200) String name,
        @Size(max = 200) String email) {}

    public record MerchantResponse(UUID id, String merchantCode, String name,
                                   String email, String status, Instant createdAt) {}

    public record CreatePaymentRequest(
        @NotNull UUID merchantId,
        @NotBlank @Size(max = 128) String merchantReference,
        @Min(value = 1, message = "amountPaise must be positive")
        @Max(value = Money.MAX_AMOUNT_PAISE,
             message = "amountPaise exceeds the 10,000,000,000 paise single-payment bound")
        long amountPaise,
        String currency) {}

    public record PaymentActionRequest(
        @Max(value = Money.MAX_AMOUNT_PAISE,
             message = "amountPaise exceeds the 10,000,000,000 paise single-payment bound")
        Long amountPaise,           // capture/refund amount; null = full amount
        Boolean simulateFailure) {} // if true, the simulated processor fails the attempt

    public record PaymentResponse(UUID id, UUID merchantId, String merchantReference,
                                  long amountPaise, String currency, String status,
                                  long capturedPaise, long refundedPaise, long feePaise,
                                  long refundablePaise, long netPayablePaise,
                                  Instant authorizedAt, Instant capturedAt,
                                  UUID settlementBatchId, Instant createdAt) {}

    public record LedgerLineResponse(String accountCode, String accountName,
                                     long debitPaise, long creditPaise, String description) {}

    public record JournalEntryResponse(String entryRef, String businessType, String businessRef,
                                       String currency, String status, Instant postedAt,
                                       String description, List<LedgerLineResponse> lines,
                                       long totalDebitsPaise, long totalCreditsPaise) {}

    public record MerchantLedgerResponse(UUID merchantId, long merchantPayableBalancePaise,
                                         String merchantPayableBalance,
                                         List<JournalEntryResponse> entries, long totalEntries) {}

    public record CreateSettlementRequest(
        @NotNull UUID merchantId,
        @NotNull LocalDate periodStart,
        @NotNull LocalDate periodEnd,
        Instant cutoffAt) {}        // null = end of periodEnd, 23:59:59 Asia/Kolkata (see SettlementCutoff)

    public record SettlementItemResponse(UUID paymentId, String merchantReference,
                                         long grossAmountPaise, long feeAmountPaise,
                                         long refundAmountPaise, long netPayablePaise) {}

    public record SettlementResponse(UUID id, String batchRef, UUID merchantId,
                                     LocalDate periodStart, LocalDate periodEnd,
                                     String status, long grossAmountPaise, long feeAmountPaise,
                                     long refundAmountPaise, long netPayablePaise,
                                     int itemCount, List<SettlementItemResponse> items,
                                     Instant cutoffAt, String cutoffTimezone, String cutoffPolicy,
                                     Instant createdAt) {}

    /** What a settlement WOULD contain, without creating anything. */
    public record SettlementPreviewResponse(UUID merchantId,
                                     LocalDate periodStart, LocalDate periodEnd,
                                     Instant cutoffAt, String cutoffTimezone, String cutoffPolicy,
                                     long grossAmountPaise, long feeAmountPaise,
                                     long refundAmountPaise, long netPayablePaise,
                                     int itemCount, List<SettlementItemResponse> items) {}

    public record PayoutRequest(Boolean simulateFailure) {} // if true, the simulated payout fails the attempt

    public record PayoutAttemptResponse(UUID id, UUID settlementBatchId, int attemptNumber,
                                        String status, long amountPaise, String failureReason,
                                        Instant createdAt) {}

    public record ReconciliationImportResponse(UUID id, String fileName, String fileHash,
                                               String status, int totalRows, int matchedCount,
                                               int exceptionCount, boolean replayed,
                                               Instant createdAt, int processedRows,
                                               int suppressedExceptionCount) {}

    public record ReconciliationExceptionResponse(UUID id, String type, String severity,
                                                  String status, UUID statementLineId,
                                                  UUID paymentId, String description,
                                                  String assignedTo, String resolutionNotes,
                                                  String resolvedBy, Instant resolvedAt,
                                                  Instant createdAt) {}

    public record ResolveExceptionRequest(
        @NotBlank @Size(max = 2000) String resolutionNotes,
        String assignedTo) {}

    public record PageResponse<T>(List<T> content, int page, int size,
                                  long totalElements, int totalPages) {}

    /** Keyset (cursor) page: no total, no offset — the next cursor is the
     *  last row's (createdAt, id). Null nextCursor means the end. */
    public record CursorPageResponse<T>(List<T> content, int size, String nextCursor) {}
}
