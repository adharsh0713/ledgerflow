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
 * full instant precision. The older payments-timeline cursor carried
 * epoch millis; that truncation re-admitted the cursor row itself
 * (its real microsecond timestamp is after the millisecond floor),
 * repeating the last row of every page. The timeline now uses this
 * encoding too; {@link #decode} still accepts the legacy epoch-millis
 * form so cursors already handed to clients keep working. Clients
 * must treat the cursor as opaque either way.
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
            // Legacy timeline cursors carry epoch millis (all digits);
            // current cursors carry a full ISO-8601 instant.
            Instant createdAt = parts[0].matches("-?\\d+")
                ? Instant.ofEpochMilli(Long.parseLong(parts[0]))
                : Instant.parse(parts[0]);
            return new Position(createdAt, UUID.fromString(parts[1]));
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw ApiException.badRequest("Invalid pagination cursor");
        }
    }
}
