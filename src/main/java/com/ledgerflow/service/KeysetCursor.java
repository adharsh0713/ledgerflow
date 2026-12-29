package com.ledgerflow.service;

import com.ledgerflow.exception.ApiException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.UUID;

/**
 * Opaque keyset cursor for the newest-first list endpoints
 * (settlements, reconciliation imports). The cursor is the
 * last row returned, identified by (createdAt, id) — the same pair
 * the payments timeline pages on, so pages are stable under
 * concurrent inserts and the ordering (createdAt desc, id desc) is
 * deterministic even when two rows share a createdAt.
 *
 * <p>Encoding is base64url("<createdAt ISO-8601 instant>|<id>"), at
 * full instant precision. The older payments-timeline cursor carries
 * epoch millis; that truncation can skip a row created in the same
 * millisecond as the cursor row but after it, so the new lists do
 * not copy it. The timeline's existing format is left untouched so
 * cursors already handed to clients keep working. Clients must treat
 * the cursor as opaque either way.
 */
public final class KeysetCursor {

    /** A decoded cursor: continue strictly after this (createdAt, id). */
    public record Position(Instant createdAt, UUID id) {}

    private KeysetCursor() {}

    public static String encode(Instant createdAt, UUID id) {
        String raw = createdAt + "|" + id;
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** An invalid cursor is a 400, the same error shape as the timeline's. */
    public static Position decode(String cursor) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor),
                StandardCharsets.UTF_8);
            String[] parts = raw.split("\\|", -1);
            if (parts.length != 2) throw new IllegalArgumentException("cursor must have 2 parts");
            return new Position(Instant.parse(parts[0]), UUID.fromString(parts[1]));
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw ApiException.badRequest("Invalid pagination cursor");
        }
    }
}
