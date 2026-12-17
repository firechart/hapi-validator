package io.github.firechart.validator.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.firechart.validator.FhirUtil;
import io.github.firechart.validator.FhirValidationRequestOptions;
import io.github.firechart.validator.FhirValidator;
import io.github.firechart.validator.FhirValidatorConfiguration;
import io.github.firechart.validator.TerminologyTelemetryLogger;
import io.github.firechart.validator.ValidationEnginePool;
import io.github.firechart.validator.ValidationTelemetry;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/// The spans and metrics of the validation, checked against a real OpenTelemetry SDK that keeps
/// everything in memory: the shape of the span tree for a single resource and for a bundle
/// validated on several engines, the phase metrics, and the reporting of terminology calls.
@SpringBootTest(properties = "validator.poolSize=4")
class TelemetryIT {

    private static final String SYNTHETIC_BUNDLE =
            "src/test/resources/fhir/synthetic/Virginia_Abby_Donnelly_c43999c5-cc27-be58-cbac-51c6d6eb3e11.json";

    @Autowired
    ValidationEnginePool pool;

    @Autowired
    FhirValidatorConfiguration configuration;

    InMemorySpanExporter spans;
    InMemoryMetricReader metrics;
    OpenTelemetrySdk sdk;
    ValidationTelemetry telemetry;
    FhirValidator validator;

    @BeforeEach
    void setUp() {
        spans = InMemorySpanExporter.create();
        metrics = InMemoryMetricReader.create();
        sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(spans))
                        .build())
                .setMeterProvider(
                        SdkMeterProvider.builder().registerMetricReader(metrics).build())
                .build();
        telemetry = new ValidationTelemetry(sdk);
        validator = new FhirValidator(pool, telemetry);
    }

    private static FhirValidationRequestOptions options() {
        var options = new FhirValidationRequestOptions();
        options.setDisableTerminology(true);
        return options;
    }

    private List<SpanData> named(String prefix) {
        return spans.getFinishedSpanItems().stream()
                .filter(s -> s.getName().startsWith(prefix))
                .toList();
    }

    private MetricData metric(String name) {
        return metrics.collectAllMetrics().stream()
                .filter(m -> m.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no metric " + name));
    }

    @Test
    void singleResource_spansAndPhaseMetrics() throws Exception {
        var bytes = Files.readAllBytes(Paths.get("src/test/resources/fhir/us-core/Patient-example.json"));

        var root = sdk.getTracer("test").spanBuilder("request").startSpan();
        try (var scope = root.makeCurrent()) {
            validator.validateBytes(bytes, configuration, options());
        } finally {
            root.end();
        }

        var rootId = root.getSpanContext().getSpanId();
        var acquire = named("validator.engine.acquire");
        var resource = named("validator.resource");
        var parse = named("validator.parse");
        assertEquals(1, acquire.size());
        assertEquals(1, resource.size());
        assertEquals(1, parse.size());
        assertEquals("validator.resource Patient", resource.get(0).getName());
        assertEquals(rootId, acquire.get(0).getParentSpanId());
        assertEquals(rootId, resource.get(0).getParentSpanId());
        assertEquals(resource.get(0).getSpanId(), parse.get(0).getParentSpanId());
        assertTrue(
                parse.get(0).getEndEpochNanos() <= resource.get(0).getEndEpochNanos(),
                "parsing must lie within the validation of the resource");
        assertTrue(parse.get(0).getEndEpochNanos() > parse.get(0).getStartEpochNanos(), "parse time was not measured");
        assertEquals("Patient", resource.get(0).getAttributes().get(ValidationTelemetry.RESOURCE_TYPE));

        assertEquals(
                1,
                metric("validator.resource.duration")
                        .getHistogramData()
                        .getPoints()
                        .size());
        var phases = metric("validator.resource.phase.duration").getHistogramData().getPoints().stream()
                .map(p -> p.getAttributes().get(ValidationTelemetry.PHASE))
                .collect(Collectors.toSet());
        assertEquals(Set.of("parse", "terminology", "validation"), phases);
        assertNotNull(metric("validator.pool.acquire.duration"));
    }

    @Test
    void bundle_spansFormATree() throws Exception {
        var bytes = Files.readAllBytes(Paths.get(SYNTHETIC_BUNDLE));
        int entries = FhirUtil.splitBundle(bytes).size();

        var root = sdk.getTracer("test").spanBuilder("request").startSpan();
        try (var scope = root.makeCurrent()) {
            validator.validateBundle(bytes, configuration, options());
        } finally {
            root.end();
        }

        var bundle = named("validator.bundle").stream()
                .filter(s -> s.getName().equals("validator.bundle"))
                .toList();
        var workers = named("validator.bundle.worker");
        var resources = named("validator.resource");
        assertEquals(1, bundle.size());
        assertEquals(root.getSpanContext().getSpanId(), bundle.get(0).getParentSpanId());
        assertEquals(4, workers.size(), "an idle pool of 4 engines must give the bundle 4 workers");
        var bundleId = bundle.get(0).getSpanId();
        assertTrue(
                workers.stream().allMatch(w -> w.getParentSpanId().equals(bundleId)), "workers belong to the bundle");

        assertEquals(entries, resources.size(), "one span per entry");
        var workerIds = workers.stream().map(SpanData::getSpanId).collect(Collectors.toSet());
        assertTrue(
                resources.stream().allMatch(r -> workerIds.contains(r.getParentSpanId())),
                "every entry belongs to a worker");
        var traceId = root.getSpanContext().getTraceId();
        assertTrue(
                spans.getFinishedSpanItems().stream()
                        .allMatch(s -> s.getTraceId().equals(traceId)),
                "everything belongs to the trace of the request");
        assertEquals(entries, named("validator.parse").size());

        var entriesPoint = metric("validator.bundle.entries")
                .getHistogramData()
                .getPoints()
                .iterator()
                .next();
        assertEquals(entries, (long) entriesPoint.getSum());
        var enginesPoint = metric("validator.bundle.engines")
                .getHistogramData()
                .getPoints()
                .iterator()
                .next();
        assertEquals(4, (long) enginesPoint.getSum());
    }

    @Test
    void terminologyCall_isAClientSpanAndAMetric() {
        var logger = new TerminologyTelemetryLogger(null, telemetry);

        var parent = sdk.getTracer("test")
                .spanBuilder("validator.resource Observation")
                .startSpan();
        try (var scope = parent.makeCurrent()) {
            logger.logRequest(
                    "POST", "https://tx.example.org/r4/ValueSet/$validate-code?code=secret", List.of(), new byte[0]);
            logger.logResponse("200", List.of(), new byte[0], 10);
            logger.logRequest("GET", "https://tx.example.org/r4/metadata", List.of(), null);
            logger.logFailure("SocketTimeoutException: timeout", 5000);
        } finally {
            parent.end();
        }

        var calls = named("terminology ");
        assertEquals(2, calls.size());
        var ok = calls.get(0);
        assertEquals("terminology POST $validate-code", ok.getName());
        assertEquals(SpanKind.CLIENT, ok.getKind());
        assertEquals(parent.getSpanContext().getSpanId(), ok.getParentSpanId());
        assertEquals(
                "https://tx.example.org/r4/ValueSet/$validate-code",
                ok.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("url.full")),
                "the query string must not leave the service");
        assertEquals("terminology GET metadata", calls.get(1).getName());
        assertEquals(
                io.opentelemetry.api.trace.StatusCode.ERROR,
                calls.get(1).getStatus().getStatusCode());

        assertEquals(
                2,
                metric("validator.terminology.request.duration")
                        .getHistogramData()
                        .getPoints()
                        .size());
    }
}
