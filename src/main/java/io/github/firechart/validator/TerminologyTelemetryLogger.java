package io.github.firechart.validator;

import java.net.URI;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.utilities.ToolingClientLogger;
import org.hl7.fhir.validation.ValidationEngine;

/// Sits where the validator logs its HTTP traffic with the terminology server, and reports every
/// call to {@link ValidationTelemetry}: a client span under the span of the resource being
/// validated, and a duration metric. The calls happen on the thread that validates, while it
/// holds an engine - this is what makes the terminology server the limit of the throughput, and
/// what these measurements are meant to show.
///
/// Everything is passed on to the logger that was installed before (the file log of
/// {@code validator.tx-log}), if there was one.
@Slf4j
public class TerminologyTelemetryLogger implements ToolingClientLogger {

    private record Pending(String method, String url, long startMillis) {}

    private final ToolingClientLogger delegate;
    private final ValidationTelemetry telemetry;
    private final ThreadLocal<Pending> pending = new ThreadLocal<>();

    public TerminologyTelemetryLogger(ToolingClientLogger delegate, ValidationTelemetry telemetry) {
        this.delegate = delegate;
        this.telemetry = telemetry;
    }

    /// Wraps the terminology logger of the engine, unless the engine has no terminology server or
    /// is wrapped already (engines that are copies of each other share their terminology client).
    public static void install(ValidationEngine engine, ValidationTelemetry telemetry) {
        try {
            var manager = engine.getContext().getTxClientManager();
            if (manager == null || !manager.hasClient()) return;
            var current = manager.getMasterClient().getLogger();
            if (current instanceof TerminologyTelemetryLogger) return;
            manager.setLogger(new TerminologyTelemetryLogger(current, telemetry));
        } catch (RuntimeException e) {
            log.warn("Calls to the terminology server will not be traced: {}", e.toString());
        }
    }

    @Override
    public void logRequest(String method, String url, List<String> headers, byte[] body) {
        pending.set(new Pending(method, url, System.currentTimeMillis()));
        if (delegate != null) delegate.logRequest(method, url, headers, body);
    }

    @Override
    public void logResponse(String outcome, List<String> headers, byte[] body, long length) {
        finished(outcome, null);
        if (delegate != null) delegate.logResponse(outcome, headers, body, length);
    }

    @Override
    public void logFailure(String error, long elapsed) {
        finished(null, error != null ? error : "failed");
        if (delegate != null) delegate.logFailure(error, elapsed);
    }

    @Override
    public String getLastId() {
        return delegate != null ? delegate.getLastId() : null;
    }

    @Override
    public void clearLastId() {
        if (delegate != null) delegate.clearLastId();
    }

    private void finished(String status, String error) {
        var request = pending.get();
        pending.remove();
        if (request == null) return;
        try {
            long elapsed = Math.max(0, System.currentTimeMillis() - request.startMillis());
            String host = null;
            String operation = "request";
            try {
                var uri = URI.create(request.url());
                host = uri.getHost();
                operation = operationOf(uri.getPath());
            } catch (RuntimeException ignored) {
                // an URL we cannot parse is still a call worth reporting
            }
            telemetry.terminologyCall(
                    request.method(), withoutQuery(request.url()), operation, host, elapsed, status, error);
        } catch (RuntimeException e) {
            log.debug("Could not record a terminology call: {}", e.toString());
        }
    }

    /// The FHIR operation or resource type a path ends with: {@code $validate-code}, {@code $expand},
    /// {@code metadata}, ... Low cardinality on purpose: it becomes a metric attribute.
    static String operationOf(String path) {
        if (path == null || path.isEmpty()) return "request";
        var segments = path.split("/");
        for (int i = segments.length - 1; i >= 0; i--) {
            if (segments[i].startsWith("$")) return segments[i];
        }
        var last = segments.length > 0 ? segments[segments.length - 1] : "";
        return switch (last) {
            case "metadata", "CodeSystem", "ValueSet", "ConceptMap", "TerminologyCapabilities" -> last;
            default -> last.isEmpty() ? "batch" : "request";
        };
    }

    /// Query strings can carry codes of the validated resource; they stay out of the telemetry.
    private static String withoutQuery(String url) {
        if (url == null) return null;
        int q = url.indexOf('?');
        return q < 0 ? url : url.substring(0, q);
    }
}
