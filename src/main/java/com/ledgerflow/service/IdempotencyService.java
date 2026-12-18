package com.ledgerflow.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerflow.domain.IdempotencyRecord;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.IdempotencyRecordRepository;
import com.ledgerflow.security.TenantContextHolder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Idempotency for write operations. Contract (see docs/adr/0002):
 * same key + same request body -> original stored response;
 * same key + different body -> 409 Conflict;
 * uniqueness is enforced by a DB unique constraint, so two concurrent
 * requests with the same key cannot both execute the business operation.
 */
@Service
public class IdempotencyService {

    private final IdempotencyRecordRepository repository;
    private final ObjectMapper objectMapper;

    public IdempotencyService(IdempotencyRecordRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    /** Current tenant for idempotency scoping (SAAS §9.6). */
    public static java.util.UUID currentTenantId() {
        return TenantContextHolder.get();
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Returns the stored response if this exact request was already processed. */
    @Transactional(readOnly = true)
    public <T> Optional<T> replay(String key, String scope, String operation,
                                  String requestHash, Class<T> type) {
        if (key == null || key.isBlank()) return Optional.empty();
        return repository.findByTenantIdAndIdempotencyKeyAndMerchantIdAndOperation(currentTenantId(), key, scope, operation)
            .map(record -> {
                if (!record.getRequestHash().equals(requestHash)) {
                    throw ApiException.conflict(
                        "Idempotency-Key '" + key + "' was already used with a different request body");
                }
                try {
                    return objectMapper.readValue(record.getResponseBody(), type);
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("Stored idempotency response is corrupt", e);
                }
            });
    }

    /** Stores the response of a completed operation. A concurrent winner
     *  raises DataIntegrityViolationException - the caller then replays. */
    @Transactional
    public void store(String key, String scope, String operation, String requestHash,
                      Object response, int httpStatus) {
        if (key == null || key.isBlank()) return;
        try {
            IdempotencyRecord record = new IdempotencyRecord();
            record.setTenantId(currentTenantId());
            record.setIdempotencyKey(key);
            record.setMerchantId(scope);
            record.setOperation(operation);
            record.setRequestHash(requestHash);
            record.setResponseBody(objectMapper.writeValueAsString(response));
            record.setHttpStatus(httpStatus);
            repository.save(record);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise idempotency response", e);
        }
    }

    public static boolean isConcurrentDuplicate(DataIntegrityViolationException e) {
        return true; // any unique-violation here means the same key was stored first
    }
}
