package com.ledgerflow.service;

/**
 * The result of an idempotent command: the response body plus the HTTP
 * status the client must see. On a replay the status is the STORED
 * status from the idempotency record, not the controller's fixed status
 * for the endpoint — a replay of a 201 create returns 201, a replay of
 * a 202-accepted operation returns 202, and so on.
 */
public record CommandResult<T>(T body, int httpStatus, boolean replayed) {

    public static <T> CommandResult<T> created(T body) {
        return new CommandResult<>(body, 201, false);
    }

    public static <T> CommandResult<T> ok(T body) {
        return new CommandResult<>(body, 200, false);
    }

    public static <T> CommandResult<T> replayed(T body, int httpStatus) {
        return new CommandResult<>(body, httpStatus, true);
    }
}
