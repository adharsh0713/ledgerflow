package com.ledgerflow.security;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Log redaction (Phase 5, matrix "Secrets" / "Logging").
 *
 * <p>No credential, session token, or raw file content may reach a log
 * line. SLF4J call sites pass only refs and summaries, but a value can
 * still arrive through an exception message (SQL text, a malformed
 * header, a user-supplied filename) or a careless format argument, so
 * every log statement that interpolates untrusted text must pass it
 * through here first. The redactor is deliberately aggressive: it masks
 * the value, never the key, so the shape of the log line survives and
 * the secret does not.
 *
 * <p>Patterns masked (case-insensitive key match, value replaced with
 * {@code [REDACTED]}):
 * <ul>
 *   <li>{@code password}, {@code passwd}, {@code pwd}, {@code secret},
 *       {@code token}, {@code api_key}, {@code apikey}, {@code auth},
 *       {@code authorization}, {@code cookie}, {@code session} — in
 *       {@code key=value}, {@code key: value} and JSON
 *       {@code "key": "value"} forms.</li>
 *   <li>Standalone secrets: {@code sk_live_...} / {@code sk_test_...}
 *       API secret prefixes, {@code ak_...} credential public ids are
 *       NOT masked (a public id is not a secret; only its secret is),
 *       Bearer/Basic auth header values, and BCrypt hashes
 *       ({@code $2a$}/{@code $2b$}/{@code $2y$}...).</li>
 *   <li>Control characters (CR/LF/tab) are stripped, so a user-supplied
 *       filename or identifier cannot forge a second log line
 *       (log injection).</li>
 * </ul>
 */
public final class LogRedactor {

    private LogRedactor() {}

    private static final Pattern KEY_VALUE = Pattern.compile(
        "(?i)(password|passwd|pwd|secret|token|api[_-]?key|auth(?:orization)?|cookie|session|csrf)"
        + "(\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|\\S+)");

    private static final Pattern JSON_VALUE = Pattern.compile(
        "(?i)(\"(?:password|passwd|pwd|secret|token|api[_-]?key|auth(?:orization)?|cookie|session|csrf)\"\\s*:\\s*\")[^\"]*(\")");

    private static final Pattern BEARER_BASIC = Pattern.compile(
        "(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9+/=_.-]+");

    private static final Pattern STRIPE_SECRET = Pattern.compile(
        "\\bsk_(?:live|test)_[A-Za-z0-9]+");

    private static final Pattern BCRYPT_HASH = Pattern.compile(
        "\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}");

    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\r\\n\\t]");

    /** Mask secrets in free text and strip CR/LF/tab (log-injection defence). */
    public static String redact(String text) {
        if (text == null) {
            return null;
        }
        String out = CONTROL_CHARS.matcher(text).replaceAll(" ");
        out = BCRYPT_HASH.matcher(out).replaceAll("[REDACTED]");
        out = STRIPE_SECRET.matcher(out).replaceAll("[REDACTED]");
        out = BEARER_BASIC.matcher(out).replaceAll("$1 [REDACTED]");
        out = JSON_VALUE.matcher(out).replaceAll("$1[REDACTED]$2");
        Matcher m = KEY_VALUE.matcher(out);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String value = m.group(3);
            String replacement = (value.startsWith("\"") || value.startsWith("'"))
                ? value.charAt(0) + "[REDACTED]" + value.charAt(0)
                : "[REDACTED]";
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + m.group(2) + replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
