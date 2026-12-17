package io.github.firechart.validator;

/// The validation engine pool cannot take the request: either too many requests are already
/// waiting, or no engine became free in time. Reported to the client as 503 with
/// {@code Retry-After} (see {@link FhirExceptionHandler}).
public class PoolBusyException extends RuntimeException {

    public PoolBusyException(String message) {
        super(message);
    }
}
