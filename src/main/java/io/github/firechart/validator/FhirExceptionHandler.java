package io.github.firechart.validator;

import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.r4.formats.JsonParser;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.hl7.fhir.r4.model.OperationOutcome.IssueSeverity;
import org.hl7.fhir.r4.model.OperationOutcome.IssueType;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/// Reports every failed request as a FHIR {@code OperationOutcome} (application/fhir+json), as
/// FHIR servers are expected to, instead of Spring's default error bodies:
///  - {@link IllegalArgumentException} from the handlers -> 400 (the request is invalid);
///  - {@link PoolBusyException} -> 503 with {@code Retry-After} (the service is overloaded);
///  - Spring MVC errors (unknown path, wrong method or media type, ...) -> their own status;
///  - anything else -> 500, with the details only in the server log.
@RestControllerAdvice
@Slf4j
public class FhirExceptionHandler {

    public static final MediaType FHIR_JSON = MediaType.parseMediaType("application/fhir+json");

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<byte[]> handleBadRequest(IllegalArgumentException ex) {
        log.warn("Bad request: {}", ex.getMessage());
        return outcome(HttpStatus.BAD_REQUEST, IssueType.INVALID, ex.getMessage());
    }

    /// Seconds a client is asked to wait before it retries a request rejected for overload.
    public static final int RETRY_AFTER_SECONDS = 5;

    private final ValidationTelemetry telemetry;

    public FhirExceptionHandler(ValidationTelemetry telemetry) {
        this.telemetry = telemetry;
    }

    @ExceptionHandler(PoolBusyException.class)
    public ResponseEntity<byte[]> handleBusy(PoolBusyException ex) {
        log.warn("Request rejected: {}", ex.getMessage());
        telemetry.rejected(ex.getReason());
        var response = outcome(HttpStatus.SERVICE_UNAVAILABLE, IssueType.THROTTLED, ex.getMessage());
        return ResponseEntity.status(response.getStatusCode())
                .headers(response.getHeaders())
                .header("Retry-After", String.valueOf(RETRY_AFTER_SECONDS))
                .body(response.getBody());
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<Void> handleNotAcceptable(HttpMediaTypeNotAcceptableException ex) {
        // The client accepts none of the media types we could answer with, error bodies included.
        return ResponseEntity.status(ex.getStatusCode()).build();
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<byte[]> handleOther(Exception ex) {
        if (ex instanceof ErrorResponse errorResponse) {
            var status = errorResponse.getStatusCode();
            var detail = errorResponse.getBody().getDetail();
            log.debug("Request failed with {}: {}", status, detail);
            return outcome(status, issueTypeFor(status), detail != null ? detail : status.toString());
        }
        log.error("Internal server error: ", ex);
        return outcome(
                HttpStatus.INTERNAL_SERVER_ERROR,
                IssueType.EXCEPTION,
                "An internal error occurred while processing the request. See the server log for details.");
    }

    /// Builds a response with the given status and an OperationOutcome holding a single error issue.
    public static ResponseEntity<byte[]> outcome(HttpStatusCode status, IssueType type, String diagnostics) {
        var oo = new OperationOutcome();
        oo.addIssue()
                .setSeverity(status.is5xxServerError() ? IssueSeverity.FATAL : IssueSeverity.ERROR)
                .setCode(type)
                .setDiagnostics(diagnostics);
        byte[] body;
        try {
            body = new JsonParser().composeBytes(oo);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return ResponseEntity.status(status).contentType(FHIR_JSON).body(body);
    }

    private static IssueType issueTypeFor(HttpStatusCode status) {
        return switch (status.value()) {
            case 404 -> IssueType.NOTFOUND;
            case 405, 415 -> IssueType.NOTSUPPORTED;
            case 413 -> IssueType.TOOLONG;
            default -> status.is5xxServerError() ? IssueType.EXCEPTION : IssueType.INVALID;
        };
    }
}
