package com.ledgerflow.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.ledgerflow.domain.IdempotencyRecord;
import com.ledgerflow.exception.ApiException;
import com.ledgerflow.repository.IdempotencyRecordRepository;
import com.ledgerflow.security.TenantContextHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Idempotency for write operations. Contract (reliability §3, ADR 0002):
 *
 * <ul>
 *   <li>New key: {@link #claim} reserves it atomically (an IN_PROGRESS
 *       row in its own short transaction) before the business transaction
 *       starts; {@link #complete} stores the result and marks the row
 *       COMPLETED inside the same transaction as the business effect.</li>
 *   <li>Existing key + same canonical request hash + COMPLETED: the
 *       stored status and body are returned (see {@link CommandResult}).</li>
 *   <li>Existing key + different hash: 409 {@code IDEMPOTENCY_MISMATCH}.</li>
 *   <li>Existing key + IN_PROGRESS: 409 {@code IDEMPOTENCY_IN_PROGRESS};
 *       no second operation is started.</li>
 *   <li>Server crash before commit: the business transaction rolls back.
 *       The claim row survives (it committed separately) and stays
 *       IN_PROGRESS until the lease expires, after which a retry
 *       reclaims it; a rolled-back transaction releases its claim
 *       immediately via {@link #releaseOnRollback}.</li>
 *   <li>Server crash after commit but before the response: the retry
 *       replays the saved result.</li>
 * </ul>
 *
 * Scope is (tenant_id, idempotency_key, merchant/payment scope,
 * operation), enforced by the DB unique constraint — never by Java
 * {@code synchronized} or an in-memory map.
 *
 * <p>Hash versions: v1 is the pre-Phase-2 ad-hoc string concat (currency
 * omitted for create, {@code -1} sentinel for null amounts); v2 is the
 * canonical JSON hash of ALL business-significant fields. A replay
 * compares with the function the stored row was written under, so a
 * hash-function change can never false-409 an old key.
 */
@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    /** Current hash function version (canonical JSON). */
    public static final int HASH_VERSION = 2;

    /** How long a crashed claim blocks its key before a retry may reclaim it. */
    public static final Duration CLAIM_LEASE = Duration.ofMinutes(10);

    private final IdempotencyRecordRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    /** Runs the rollback release in a genuinely new transaction (LF-003). */
    private final TransactionTemplate txNew;

    public IdempotencyService(IdempotencyRecordRepository repository, ObjectMapper objectMapper,
                              Clock clock, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.txNew = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        if (this.txNew != null) {
            this.txNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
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

    /**
     * Build a canonical-hash field map from alternating key/value pairs.
     * Unlike {@code Map.of}, null values are allowed and hash as JSON
     * null, so "no amount supplied" hashes differently from any amount.
     */
    public static Map<String, Object> fields(Object... keyValues) {
        if (keyValues.length % 2 != 0) {
            throw new IllegalArgumentException("fields() needs alternating key/value pairs");
        }
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    /**
     * Canonical (v2) hash: SHA-256 of the JSON object of the given fields,
     * keys sorted, nulls explicit. Field order in the caller's map does
     * not matter; every business-significant field must be present
     * (including currency), and no volatile field (request id, server
     * timestamps) may be.
     */    public String canonicalHash(Map<String, Object> fields) {
        try {
            String json = objectMapper.writeValueAsString(new TreeMap<>(fields));
            return sha256Hex(json);
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot hash idempotency fields", e);
        }
    }

    /** Legacy (v1) hash: the pre-Phase-2 ad-hoc {@code a|b|c} concat. */
    public static String legacyHash(String... parts) {
        return sha256Hex(String.join("|", parts));
    }

    /** Outcome of {@link #claim}: either the caller owns the key and must
     *  execute, or the stored result is replayed. */
    public record Claim<T>(boolean replayed, T body, int httpStatus) {
        public static <T> Claim<T> owned() {
            return new Claim<>(false, null, 0);
        }
        public static <T> Claim<T> replayed(T body, int httpStatus) {
            return new Claim<>(true, body, httpStatus);
        }
    }

    /**
     * Reserve a key, or replay / reject. Runs in its own short transaction
     * so the IN_PROGRESS row is visible to concurrent duplicates before
     * the business transaction starts. A null/blank key means "no
     * idempotency requested": the claim is a no-op and the caller executes
     * unconditionally.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public <T> Claim<T> claim(String key, String scope, String operation,
                              String canonicalHash, String legacyHash, Class<T> type) {
        if (key == null || key.isBlank()) return Claim.owned();
        for (int attempt = 0; attempt < 2; attempt++) {
            Optional<IdempotencyRecord> existing = repository
                .findByTenantIdAndIdempotencyKeyAndMerchantIdAndOperation(
                    currentTenantId(), key, scope, operation);
            if (existing.isPresent()) {
                IdempotencyRecord record = existing.get();
                String expectedHash = record.getHashVersion() == 1 ? legacyHash : canonicalHash;
                if (!record.getRequestHash().equals(expectedHash)) {
                    throw ApiException.withCode(HttpStatus.CONFLICT, "IDEMPOTENCY_MISMATCH",
                        "Idempotency-Key '" + key + "' was already used with a different request body");
                }
                if ("COMPLETED".equals(record.getStatus())) {
                    return Claim.replayed(readBody(record, type), record.getHttpStatus());
                }
                if (isStale(record)) {
                    // The original claimant crashed or its transaction rolled
                    // back without releasing: reclaim the key.
                    log.warn("Reclaiming stale IN_PROGRESS idempotency claim key={} operation={} "
                        + "createdAt={}", key, operation, record.getCreatedAt());
                    repository.delete(record);
                    continue;
                }
                throw ApiException.withCode(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
                    "Idempotency-Key '" + key + "' is already in progress; "
                        + "retry with the same key to receive the stored result");
            }
            try {
                IdempotencyRecord record = new IdempotencyRecord();
                record.setTenantId(currentTenantId());
                record.setIdempotencyKey(key);
                record.setMerchantId(scope);
                record.setOperation(operation);
                record.setRequestHash(canonicalHash);
                record.setHashVersion(HASH_VERSION);
                record.setStatus("IN_PROGRESS");
                record.setResponseBody("{}");
                record.setHttpStatus(0);
                repository.save(record);
                return Claim.owned();
            } catch (DataIntegrityViolationException e) {
                // A concurrent claim won the race between our read and our
                // insert: re-read once and answer from the winner's row.
                log.debug("Idempotency claim race for key={} operation={}; re-reading",
                    key, operation);
            }
        }
        // The second read found no row and the second insert still collided
        // (a pathological race): fail safe — the caller retries, and the
        // retry replays or reclaims instead of double-executing.
        throw ApiException.withCode(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
            "Idempotency-Key '" + key + "' is already in progress; "
                + "retry with the same key to receive the stored result");
    }

    /**
     * Store the completed result in the same transaction as the business
     * effect (REQUIRED: joins the caller's transaction). If the business
     * transaction rolls back, this update rolls back with it and the row
     * stays IN_PROGRESS until released or reclaimed. The hashes are
     * stored with the row so a later retry compares against the function
     * that actually produced them (see {@link #claim}).
     */
    @Transactional
    public void complete(String key, String scope, String operation,
                         String canonicalHash, String legacyHash,
                         Object response, int httpStatus) {
        if (key == null || key.isBlank()) return;
        Optional<IdempotencyRecord> existing = repository
            .findByTenantIdAndIdempotencyKeyAndMerchantIdAndOperation(
                currentTenantId(), key, scope, operation);
        try {
            String body = objectMapper.writeValueAsString(response);
            if (existing.isEmpty()) {
                // Defensive: the claim was released (e.g. the 202 refund
                // path rolled back) before this completion. Store
                // COMPLETED directly in this tx rather than failing the
                // business operation — with the real hashes, so a later
                // retry of the same key replays instead of mismatching.
                IdempotencyRecord record = new IdempotencyRecord();
                record.setTenantId(currentTenantId());
                record.setIdempotencyKey(key);
                record.setMerchantId(scope);
                record.setOperation(operation);
                record.setRequestHash(canonicalHash);
                record.setHashVersion(HASH_VERSION);
                record.setStatus("COMPLETED");
                record.setResponseBody(body);
                record.setHttpStatus(httpStatus);
                repository.save(record);
                return;
            }
            IdempotencyRecord record = existing.get();
            if ("COMPLETED".equals(record.getStatus())) return; // already stored; keep the first result
            record.setResponseBody(body);
            record.setHttpStatus(httpStatus);
            record.setStatus("COMPLETED");
            repository.save(record);
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot serialise idempotency response", e);
        }
    }

    /** Canonical + legacy hashes for a refund of a known amount (shared
     *  by the refund entry points and the approval executor, so the
     *  approval completes exactly the hash the request claimed). */
    public Hashes refundHashes(java.util.UUID paymentId, long amountPaise, boolean simulateFailure) {
        return new Hashes(
            canonicalHash(fields(
                "paymentId", paymentId.toString(),
                "amountPaise", amountPaise,
                "simulateFailure", simulateFailure)),
            legacyHash("REFUND", paymentId.toString(), String.valueOf(amountPaise)));
    }

    /** A canonical (v2) + legacy (v1) hash pair for one request. */
    public record Hashes(String canonical, String legacy) {}

    /**
     * Register a release of this claim if the ambient (business)
     * transaction rolls back. The release runs after completion, outside
     * the rolled-back transaction, so it can never block on the row locks
     * that transaction held — a release issued from inside the failing
     * transaction itself could deadlock against its own uncommitted
     * update of the claim row. On commit nothing is released: the row is
     * COMPLETED by then. A process crash never runs this hook, which is
     * exactly what the lease ({@link #CLAIM_LEASE}) is for.
     *
     * <p>LF-003: the release MUST run in a new transaction started
     * explicitly via {@link #txNew}. The previous implementation called
     * the {@code @Transactional(REQUIRES_NEW)} {@link #release} method by
     * self-invocation from the after-completion hook, which bypasses the
     * Spring proxy: the delete joined the already-rolled-back
     * transaction (whose resources are still bound while
     * after-completion hooks run) and never committed, so a failed
     * request poisoned its key until the lease expired and an
     * above-threshold refund retry got 409 instead of 202.
     */
    public void releaseOnRollback(String key, String scope, String operation,
                                  String canonicalHash, String legacyHash) {
        if (key == null || key.isBlank()) return;
        if (!TransactionSynchronizationManager.isActualTransactionActive()) return;
        // Capture the tenant now: the hook runs after the business
        // transaction completes, and the claim belongs to this tenant
        // whatever the holder says by then.
        java.util.UUID tenantId = currentTenantId();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                    try {
                        releaseInNewTransaction(tenantId, key, scope, operation,
                            canonicalHash, legacyHash);
                    } catch (RuntimeException e) {
                        log.warn("Failed to release rolled-back idempotency claim key={} "
                            + "operation={}; the lease will reclaim it: {}",
                            key, operation, e.toString());
                    }
                }
            }
        });
    }

    /** Delete an IN_PROGRESS claim (own transaction). Never deletes a COMPLETED row. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void release(String key, String scope, String operation,
                        String canonicalHash, String legacyHash) {
        doRelease(currentTenantId(), key, scope, operation, canonicalHash, legacyHash);
    }

    /**
     * The rollback-hook release: suspends whatever transaction resources
     * are still bound and deletes the claim in a fresh transaction that
     * actually commits. The tenant holder is pinned to the claim's
     * tenant for the connection checkout (RLS) and restored after.
     */
    private void releaseInNewTransaction(java.util.UUID tenantId, String key, String scope,
                                         String operation, String canonicalHash,
                                         String legacyHash) {
        if (txNew == null) {
            doRelease(tenantId, key, scope, operation, canonicalHash, legacyHash);
            return;
        }
        java.util.UUID previous = TenantContextHolder.getRaw();
        TenantContextHolder.set(tenantId);
        try {
            txNew.execute(status -> {
                doRelease(tenantId, key, scope, operation, canonicalHash, legacyHash);
                return null;
            });
        } finally {
            if (previous == null) TenantContextHolder.clear();
            else TenantContextHolder.set(previous);
        }
    }

    private void doRelease(java.util.UUID tenantId, String key, String scope, String operation,
                           String canonicalHash, String legacyHash) {
        if (key == null || key.isBlank()) return;
        repository.findByTenantIdAndIdempotencyKeyAndMerchantIdAndOperation(
                tenantId, key, scope, operation)
            .ifPresent(record -> {
                if (!"IN_PROGRESS".equals(record.getStatus())) return;
                String expectedHash = record.getHashVersion() == 1 ? legacyHash : canonicalHash;
                if (record.getRequestHash().equals(expectedHash)) {
                    repository.delete(record);
                }
            });
    }

    private boolean isStale(IdempotencyRecord record) {
        Instant createdAt = record.getCreatedAt();
        return createdAt != null && createdAt.plus(CLAIM_LEASE).isBefore(Instant.now(clock));
    }

    private <T> T readBody(IdempotencyRecord record, Class<T> type) {
        try {
            return objectMapper.readValue(record.getResponseBody(), type);
        } catch (JacksonException e) {
            throw new IllegalStateException("Stored idempotency response is corrupt", e);
        }
    }
}
