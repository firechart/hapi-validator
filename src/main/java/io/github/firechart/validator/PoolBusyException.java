package io.github.firechart.validator;

/// The validation engine pool cannot take the request: either too many requests are already
/// waiting, or no engine became free in time. Reported to the client as 503 with
/// {@code Retry-After} (see {@link FhirExceptionHandler}).
public class PoolBusyException extends RuntimeException {

    public static final String QUEUE_FULL = "queue_full";
    public static final String ACQUIRE_TIMEOUT = "acquire_timeout";

    private final String reason;

    public PoolBusyException(String reason, String message) {
        super(message);
        this.reason = reason;
    }

    /// {@link #QUEUE_FULL} or {@link #ACQUIRE_TIMEOUT}.
    public String getReason() {
        return reason;
    }
}
