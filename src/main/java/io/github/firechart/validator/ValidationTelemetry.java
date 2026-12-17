package io.github.firechart.validator;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongHistogram;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.validation.BaseValidator;
import org.hl7.fhir.validation.ValidationTimeTracker;
import org.hl7.fhir.validation.instance.InstanceValidator;

/// Traces and metrics of the validation itself (the HTTP layer is covered by the OpenTelemetry
/// Spring Boot starter). Everything goes through the OpenTelemetry API, so with the SDK disabled
/// the calls cost next to nothing.
///
/// Spans, below the server span of the request:
/// <pre>
/// POST /$validate
///   validator.engine.acquire          waiting for a free engine
///   validator.resource Patient        one resource, start to finish
///     validator.parse                 JSON to the element model
///     terminology POST $validate-code one span per HTTP call to the terminology server
///
/// POST /$validate-bundle
///   validator.bundle
///     validator.engine.acquire
///     validator.bundle.worker         one per engine that works on the bundle
///       validator.resource Patient    one per entry, with the same children as above
/// </pre>
///
/// Metrics (all names start with {@code validator.}): see README, section Observability.
@Slf4j
public class ValidationTelemetry {

    public static final String INSTRUMENTATION_NAME = "io.github.firechart.validator";

    public static final AttributeKey<String> OPERATION = AttributeKey.stringKey("validator.operation");
    public static final AttributeKey<String> RESOURCE_TYPE = AttributeKey.stringKey("fhir.resource.type");
    public static final AttributeKey<Boolean> TERMINOLOGY = AttributeKey.booleanKey("validator.terminology");
    public static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("validator.outcome");
    public static final AttributeKey<String> PHASE = AttributeKey.stringKey("validator.phase");
    public static final AttributeKey<String> REASON = AttributeKey.stringKey("validator.reason");
    public static final AttributeKey<String> STATE = AttributeKey.stringKey("validator.engine.state");
    public static final AttributeKey<String> REQUEST_ID = AttributeKey.stringKey("validator.request.id");

    public static final String OPERATION_VALIDATE = "validate";
    public static final String OPERATION_VALIDATE_BUNDLE = "validate-bundle";

    private static final AttributeKey<Long> SIZE = AttributeKey.longKey("validator.resource.size");
    private static final AttributeKey<Long> ERRORS = AttributeKey.longKey("validator.issues.errors");
    private static final AttributeKey<Long> WARNINGS = AttributeKey.longKey("validator.issues.warnings");
    private static final AttributeKey<Double> PARSE_MS = AttributeKey.doubleKey("validator.time.parse_ms");
    private static final AttributeKey<Double> TX_MS = AttributeKey.doubleKey("validator.time.terminology_ms");
    private static final AttributeKey<Double> FHIRPATH_MS = AttributeKey.doubleKey("validator.time.fhirpath_ms");
    private static final AttributeKey<Double> NO_TX_MS =
            AttributeKey.doubleKey("validator.time.without_terminology_ms");
    private static final AttributeKey<Long> ENTRY_INDEX = AttributeKey.longKey("validator.bundle.entry.index");
    private static final AttributeKey<String> ENTRY_URL = AttributeKey.stringKey("validator.bundle.entry.full_url");
    private static final AttributeKey<Long> ENTRIES = AttributeKey.longKey("validator.bundle.entries");
    private static final AttributeKey<Long> ENGINES = AttributeKey.longKey("validator.bundle.engines");
    private static final AttributeKey<Boolean> HELPER = AttributeKey.booleanKey("validator.bundle.worker.helper");

    /// Bucket boundaries in seconds: validation takes from a fraction of a millisecond to minutes.
    private static final List<Double> SECONDS = List.of(
            0.0005, 0.001, 0.0025, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0, 120.0);

    private static final Field TIME_TRACKER = timeTrackerField();

    private final Tracer tracer;
    private final DoubleHistogram resourceDuration;
    private final DoubleHistogram phaseDuration;
    private final LongHistogram resourceSize;
    private final DoubleHistogram bundleDuration;
    private final LongHistogram bundleEntries;
    private final LongHistogram bundleEngines;
    private final DoubleHistogram acquireDuration;
    private final LongCounter rejected;
    private final DoubleHistogram terminologyDuration;

    /// Telemetry that records nothing.
    public static ValidationTelemetry noop() {
        return new ValidationTelemetry(OpenTelemetry.noop());
    }

    public ValidationTelemetry(OpenTelemetry openTelemetry) {
        tracer = openTelemetry.getTracer(INSTRUMENTATION_NAME);
        var meter = openTelemetry.getMeter(INSTRUMENTATION_NAME);
        resourceDuration = meter.histogramBuilder("validator.resource.duration")
                .setUnit("s")
                .setDescription("Time to validate one resource: a $validate request or one entry of a bundle")
                .setExplicitBucketBoundariesAdvice(SECONDS)
                .build();
        phaseDuration = meter.histogramBuilder("validator.resource.phase.duration")
                .setUnit("s")
                .setDescription("Time of one resource by phase: parse, terminology, validation (the rest)")
                .setExplicitBucketBoundariesAdvice(SECONDS)
                .build();
        resourceSize = meter.histogramBuilder("validator.resource.size")
                .ofLongs()
                .setUnit("By")
                .setDescription("Size of the validated resource")
                .setExplicitBucketBoundariesAdvice(List.of(
                        1_000L, 5_000L, 10_000L, 50_000L, 100_000L, 500_000L, 1_000_000L, 10_000_000L, 100_000_000L))
                .build();
        bundleDuration = meter.histogramBuilder("validator.bundle.duration")
                .setUnit("s")
                .setDescription("Time to validate all entries of a bundle")
                .setExplicitBucketBoundariesAdvice(SECONDS)
                .build();
        bundleEntries = meter.histogramBuilder("validator.bundle.entries")
                .ofLongs()
                .setUnit("{entry}")
                .setDescription("Entries in a validated bundle")
                .setExplicitBucketBoundariesAdvice(List.of(1L, 10L, 50L, 100L, 500L, 1_000L, 5_000L, 10_000L))
                .build();
        bundleEngines = meter.histogramBuilder("validator.bundle.engines")
                .ofLongs()
                .setUnit("{engine}")
                .setDescription("Engines that worked on a bundle at the same time")
                .setExplicitBucketBoundariesAdvice(List.of(1L, 2L, 4L, 8L, 16L, 32L, 64L))
                .build();
        acquireDuration = meter.histogramBuilder("validator.pool.acquire.duration")
                .setUnit("s")
                .setDescription("Time a request waited for a free validation engine")
                .setExplicitBucketBoundariesAdvice(SECONDS)
                .build();
        rejected = meter.counterBuilder("validator.pool.rejected")
                .setUnit("{request}")
                .setDescription("Requests rejected with 503: queue_full or acquire_timeout")
                .build();
        terminologyDuration = meter.histogramBuilder("validator.terminology.request.duration")
                .setUnit("s")
                .setDescription("Time of one HTTP call to the terminology server")
                .setExplicitBucketBoundariesAdvice(SECONDS)
                .build();
    }

    /// Registers the gauges of the pool and starts measuring the calls of its engines to the
    /// terminology server.
    public void observe(OpenTelemetry openTelemetry, ValidationEnginePool pool) {
        var meter = openTelemetry.getMeter(INSTRUMENTATION_NAME);
        meter.gaugeBuilder("validator.pool.engines")
                .ofLongs()
                .setUnit("{engine}")
                .setDescription("Validation engines by state: busy or idle")
                .buildWithCallback(measurement -> {
                    int idle = pool.idle();
                    measurement.record(idle, Attributes.of(STATE, "idle"));
                    measurement.record(pool.size() - idle, Attributes.of(STATE, "busy"));
                });
        meter.gaugeBuilder("validator.pool.waiting")
                .ofLongs()
                .setUnit("{request}")
                .setDescription("Requests waiting for a free validation engine")
                .buildWithCallback(measurement -> measurement.record(pool.waiting()));
        meter.gaugeBuilder("validator.pool.requests")
                .ofLongs()
                .setUnit("{request}")
                .setDescription(
                        "Requests inside the service: validated or waiting. Its limit is pool size + queue size")
                .buildWithCallback(measurement -> measurement.record(pool.admitted()));
        for (var engine : pool.engines()) {
            TerminologyTelemetryLogger.install(engine, this);
        }
    }

    public Tracer tracer() {
        return tracer;
    }

    // ---------------------------------------------------------------------------------------
    // Pool
    // ---------------------------------------------------------------------------------------

    public Span startAcquire() {
        return tracer.spanBuilder("validator.engine.acquire").startSpan();
    }

    public void endAcquire(Span span, long startNanos, String operation, Throwable failure) {
        acquireDuration.record(seconds(System.nanoTime() - startNanos), Attributes.of(OPERATION, operation));
        end(span, failure);
    }

    public void rejected(String reason) {
        rejected.add(1, Attributes.of(REASON, reason));
    }

    // ---------------------------------------------------------------------------------------
    // One resource
    // ---------------------------------------------------------------------------------------

    /// The times of a validator at some moment; the difference of two is the time of what
    /// happened in between.
    public record Times(long overall, long parse, long terminology, long fhirPath) {
        static final Times ZERO = new Times(0, 0, 0, 0);

        Times minus(Times earlier) {
            return new Times(
                    overall - earlier.overall,
                    parse - earlier.parse,
                    terminology - earlier.terminology,
                    fhirPath - earlier.fhirPath);
        }
    }

    /// Reads the accumulated times of a validator, in nanoseconds.
    public static Times times(InstanceValidator validator) {
        if (TIME_TRACKER == null) return Times.ZERO;
        try {
            var tracker = (ValidationTimeTracker) TIME_TRACKER.get(validator);
            return new Times(tracker.getOverall(), tracker.getLoadTime(), tracker.getTxTime(), tracker.getFpeTime());
        } catch (IllegalAccessException | RuntimeException e) {
            return Times.ZERO;
        }
    }

    public Span startResource(String operation, String resourceType, int size, boolean terminology) {
        return tracer.spanBuilder("validator.resource" + (resourceType != null ? " " + resourceType : ""))
                .setAttribute(OPERATION, operation)
                .setAttribute(RESOURCE_TYPE, resourceType != null ? resourceType : "unknown")
                .setAttribute(SIZE, (long) size)
                .setAttribute(TERMINOLOGY, terminology)
                .startSpan();
    }

    public void bundleEntry(Span resourceSpan, int index, String fullUrl) {
        resourceSpan.setAttribute(ENTRY_INDEX, (long) index);
        if (fullUrl != null) {
            resourceSpan.setAttribute(ENTRY_URL, fullUrl);
        }
    }

    /// Ends the span of a resource and records its metrics.
    ///
    /// @param startNanos {@link System#nanoTime()} when the validation of the resource started
    /// @param startInstant the same moment as wall-clock time
    /// @param times what the validator spent on this resource
    /// @param outcome valid, invalid (the resource has errors) or failed (the validation itself failed)
    public void endResource(
            Span span,
            String operation,
            String resourceType,
            int size,
            boolean terminology,
            long startNanos,
            Instant startInstant,
            Times times,
            String outcome,
            long errors,
            long warnings) {
        long total = System.nanoTime() - startNanos;
        // The validator does not see everything (e.g. building the outcome), so the measured
        // total is the reference and the phases are clipped to it.
        long parse = Math.min(times.parse(), total);
        long tx = Math.min(times.terminology(), total - parse);
        long rest = total - parse - tx;

        var type = resourceType != null ? resourceType : "unknown";
        var attributes =
                Attributes.of(OPERATION, operation, RESOURCE_TYPE, type, TERMINOLOGY, terminology, OUTCOME, outcome);
        resourceDuration.record(seconds(total), attributes);
        resourceSize.record(size, Attributes.of(OPERATION, operation));
        var phase = Attributes.builder().put(OPERATION, operation).put(TERMINOLOGY, terminology);
        phaseDuration.record(seconds(parse), phase.put(PHASE, "parse").build());
        phaseDuration.record(seconds(tx), phase.put(PHASE, "terminology").build());
        phaseDuration.record(seconds(rest), phase.put(PHASE, "validation").build());

        if (span.isRecording()) {
            // Parsing is the first thing the validator does, so it can be shown as a span of its own.
            tracer.spanBuilder("validator.parse")
                    .setParent(Context.current().with(span))
                    .setStartTimestamp(startInstant)
                    .startSpan()
                    .end(startInstant.plusNanos(parse));
            span.setAttribute(OUTCOME, outcome);
            span.setAttribute(ERRORS, errors);
            span.setAttribute(WARNINGS, warnings);
            span.setAttribute(PARSE_MS, millis(parse));
            span.setAttribute(TX_MS, millis(tx));
            span.setAttribute(FHIRPATH_MS, millis(times.fhirPath()));
            span.setAttribute(NO_TX_MS, millis(total - tx));
            if ("failed".equals(outcome)) {
                span.setStatus(StatusCode.ERROR);
            }
        }
        span.end();
    }

    // ---------------------------------------------------------------------------------------
    // Bundle
    // ---------------------------------------------------------------------------------------

    public Span startBundle(int entries, int size, boolean terminology) {
        return tracer.spanBuilder("validator.bundle")
                .setAttribute(ENTRIES, (long) entries)
                .setAttribute(SIZE, (long) size)
                .setAttribute(TERMINOLOGY, terminology)
                .startSpan();
    }

    public void endBundle(
            Span span, long startNanos, int entries, int engines, boolean terminology, Throwable failure) {
        var attributes = Attributes.of(TERMINOLOGY, terminology);
        bundleDuration.record(seconds(System.nanoTime() - startNanos), attributes);
        bundleEntries.record(entries);
        bundleEngines.record(engines);
        span.setAttribute(ENGINES, (long) engines);
        end(span, failure);
    }

    public Span startWorker(Context parent, boolean helper) {
        return tracer.spanBuilder("validator.bundle.worker")
                .setParent(parent)
                .setAttribute(HELPER, helper)
                .startSpan();
    }

    // ---------------------------------------------------------------------------------------
    // Terminology server
    // ---------------------------------------------------------------------------------------

    /// Records one finished HTTP call to the terminology server as a client span under the
    /// current span, and in the metrics.
    public void terminologyCall(
            String method, String url, String operation, String host, long elapsedMillis, String status, String error) {
        var end = Instant.now();
        var attributes = Attributes.builder()
                .put("http.request.method", method != null ? method : "_OTHER")
                .put("validator.terminology.operation", operation)
                .put("server.address", host != null ? host : "unknown")
                .put(OUTCOME, error != null ? "failed" : status != null ? status : "unknown")
                .build();
        terminologyDuration.record(elapsedMillis / 1000.0, attributes);

        var span = tracer.spanBuilder("terminology " + (method != null ? method + " " : "") + operation)
                .setSpanKind(SpanKind.CLIENT)
                .setStartTimestamp(end.minusMillis(elapsedMillis))
                .setAllAttributes(attributes)
                .startSpan();
        if (url != null) {
            span.setAttribute("url.full", url);
        }
        if (status != null) {
            try {
                span.setAttribute("http.response.status_code", Long.parseLong(status));
            } catch (NumberFormatException ignored) {
                // not an HTTP status
            }
        }
        if (error != null) {
            span.setStatus(StatusCode.ERROR, error);
        } else if (status != null && (status.startsWith("4") || status.startsWith("5"))) {
            span.setStatus(StatusCode.ERROR);
        }
        span.end(end);
    }

    // ---------------------------------------------------------------------------------------

    public static void end(Span span, Throwable failure) {
        if (failure != null) {
            span.recordException(failure);
            span.setStatus(StatusCode.ERROR, String.valueOf(failure.getMessage()));
        }
        span.end();
    }

    private static double seconds(long nanos) {
        return nanos / (double) TimeUnit.SECONDS.toNanos(1);
    }

    private static double millis(long nanos) {
        return Math.round(nanos / 1000.0) / 1000.0;
    }

    /// The validator keeps its time tracker to itself; its report ({@code reportTimes()}) is a
    /// string in whole milliseconds, too coarse for resources that take less than one.
    private static Field timeTrackerField() {
        try {
            var field = BaseValidator.class.getDeclaredField("timeTracker");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException e) {
            log.warn(
                    "The time tracker of the validator is not accessible; phase times will be reported as 0: {}",
                    e.toString());
            return null;
        }
    }
}
