package io.github.firechart.validator.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.firechart.validator.FhirEntryLax;
import io.github.firechart.validator.FhirUtil;
import io.github.firechart.validator.FhirValidationRequestOptions;
import io.github.firechart.validator.FhirValidator;
import io.github.firechart.validator.FhirValidatorApplication;
import io.github.firechart.validator.FhirValidatorConfiguration;
import io.github.firechart.validator.ValidationEnginePool;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.utilities.TimeTracker;
import org.hl7.fhir.utilities.VersionUtilities;
import org.hl7.fhir.utilities.validation.ValidationMessage;
import org.hl7.fhir.validation.ValidationEngine;
import org.hl7.fhir.validation.service.ValidationService;
import org.hl7.fhir.validation.service.model.InstanceValidatorParameters;
import org.hl7.fhir.validation.service.model.ValidationEngineParameters;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/// Integration tests for the FHIR validator implementation. These exercise the real
/// {@link FhirValidator} code paths against real HAPI validation engines (with the configured
/// implementation guides loaded), covering:
///  1) Bundle splitting and validation of individual resources;
///  2) Validation using a terminology server (skipped if the server is unreachable);
///  3) Validation without a terminology server.
@SpringBootTest(properties = "validator.poolSize=4")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Slf4j
class IntegrationIT {

    /// A synthetic patient record: a transaction Bundle with ~750 entries.
    private static final String SYNTHETIC_BUNDLE =
            "fhir/synthetic/Virginia_Abby_Donnelly_c43999c5-cc27-be58-cbac-51c6d6eb3e11.json";

    @Autowired
    FhirValidatorConfiguration configuration;

    @Autowired
    FhirValidator validator;

    // ---------------------------------------------------------------------------------------
    // 1) Bundle splitting and validating individual resources
    // ---------------------------------------------------------------------------------------

    /// Verifies the three core guarantees of the lax bundle split/validate flow:
    /// equal entry count, preserved order, and preserved fullUrl. Uses a small inline batch
    /// bundle (including an entry with no resource) so the assertions are exact.
    @Test
    @Order(1)
    void bundleSplit_preservesCountOrderAndFullUrl() throws Throwable {
        var bundleJson = """
                {
                  "resourceType": "Bundle",
                  "type": "batch",
                  "entry": [
                    { "fullUrl": "urn:uuid:11111111-1111-1111-1111-111111111111",
                      "resource": { "resourceType": "Patient", "id": "p1" } },
                    { "fullUrl": "urn:uuid:22222222-2222-2222-2222-222222222222",
                      "resource": { "resourceType": "Observation", "id": "o1", "status": "final", "code": { "text": "x" } } },
                    { "fullUrl": "urn:uuid:33333333-3333-3333-3333-333333333333" }
                  ]
                }
                """;
        var expectedFullUrls = List.of(
                "urn:uuid:11111111-1111-1111-1111-111111111111",
                "urn:uuid:22222222-2222-2222-2222-222222222222",
                "urn:uuid:33333333-3333-3333-3333-333333333333");
        var bundleBytes = bundleJson.getBytes(StandardCharsets.UTF_8);

        // splitBundle: one entry per request entry, in order, with fullUrl carried over.
        List<FhirEntryLax> entries = FhirUtil.splitBundle(bundleBytes);
        assertEquals(3, entries.size(), "splitBundle must return one entry per request entry");
        assertEquals(
                expectedFullUrls,
                entries.stream().map(FhirEntryLax::getFullUrl).toList(),
                "splitBundle must preserve fullUrl and order");
        // The entry with no resource must still be represented (lax handling).
        assertNotNull(entries.get(2).getResourceByteArray(), "missing resource must be substituted, not dropped");

        // validateBundle: response is a batch-response with matching count, order and fullUrls.
        var options = new FhirValidationRequestOptions();
        options.setDisableTerminology(true);
        var result = validator.validateBundle(bundleBytes, configuration, options);

        var response = parseR4Bundle(result.getResourceBytes());
        assertEquals(org.hl7.fhir.r4.model.Bundle.BundleType.BATCHRESPONSE, response.getType());
        assertEquals(3, response.getEntry().size(), "response Bundle must have the same entry count as the request");
        assertEquals(
                expectedFullUrls,
                response.getEntry().stream().map(e -> e.getFullUrl()).toList(),
                "response entries must keep request fullUrl and order");
        for (var e : response.getEntry()) {
            assertTrue(
                    e.hasResponse() && e.getResponse().hasOutcome(),
                    "every response entry must carry an OperationOutcome");
            assertTrue(
                    List.of("200", "400").contains(e.getResponse().getStatus()),
                    "every response entry must have a 200/400 status");
        }
    }

    /// Splits and validates a real, large transaction bundle (a synthetic patient record with
    /// ~750 entries) and asserts that the request/response entry counts stay in lock-step.
    /// The entries of a bundle are validated by several engines at once (the pool has 4 here). The
    /// response must be exactly the one that a single engine produces, entry by entry.
    @Test
    @Order(2)
    void validateBundle_onSeveralEngines_givesTheSameResponseAsOnOne() throws Throwable {
        var bundleBytes = loadResource(SYNTHETIC_BUNDLE);
        var options = new FhirValidationRequestOptions();
        options.setDisableTerminology(true);

        var oneEngine = new FhirValidatorConfiguration();
        oneEngine.setRemoveText(configuration.getRemoveText());
        oneEngine.setBundleParallelism(1);
        var expected = validator.validateBundle(bundleBytes, oneEngine, options);

        for (int run = 0; run < 3; run++) {
            var actual = validator.validateBundle(bundleBytes, configuration, options);
            assertEquals(
                    new String(expected.getResourceBytes(), StandardCharsets.UTF_8),
                    new String(actual.getResourceBytes(), StandardCharsets.UTF_8),
                    "parallel validation must not change the response");
        }
    }

    @Test
    @Order(2)
    void validateBundle_realBatchBundle_countMatches() throws Throwable {
        var bundleBytes = loadResource(SYNTHETIC_BUNDLE);

        var splitCount = FhirUtil.splitBundle(bundleBytes).size();
        assertTrue(splitCount > 1, "the test bundle is expected to contain many entries");

        var options = new FhirValidationRequestOptions();
        options.setDisableTerminology(true);
        var result = validator.validateBundle(bundleBytes, configuration, options);

        var response = parseR4Bundle(result.getResourceBytes());
        assertEquals(org.hl7.fhir.r4.model.Bundle.BundleType.BATCHRESPONSE, response.getType());
        assertEquals(
                splitCount,
                response.getEntry().size(),
                "response entry count must equal the number of split request entries");
        for (var e : response.getEntry()) {
            assertTrue(
                    e.hasResponse() && e.getResponse().hasOutcome(),
                    "every response entry must carry an OperationOutcome");
        }
        log.info("synthetic bundle: validated {} entries", response.getEntry().size());
    }

    /// An entry without a resource must not abort the batch: every request entry still yields
    /// a response entry. No "ill-formed" fixture file is shipped, so this uses an inline bundle
    /// (mirrors the entry-without-a-resource case from {@link #bundleSplit_preservesCountOrderAndFullUrl}).
    @Test
    @Order(3)
    void validateBundle_illFormed_keepsAllEntries() throws Throwable {
        var bundleJson = """
                {
                  "resourceType": "Bundle",
                  "type": "batch",
                  "entry": [
                    { "fullUrl": "urn:uuid:44444444-4444-4444-4444-444444444444",
                      "resource": { "resourceType": "Patient", "id": "p1" } },
                    { "fullUrl": "urn:uuid:55555555-5555-5555-5555-555555555555" },
                    { "fullUrl": "urn:uuid:66666666-6666-6666-6666-666666666666",
                      "resource": { "resourceType": "Observation" } }
                  ]
                }
                """;
        var bundleBytes = bundleJson.getBytes(StandardCharsets.UTF_8);

        var splitCount = FhirUtil.splitBundle(bundleBytes).size();

        var options = new FhirValidationRequestOptions();
        options.setDisableTerminology(true);
        var result = validator.validateBundle(bundleBytes, configuration, options);

        var response = parseR4Bundle(result.getResourceBytes());
        assertEquals(
                splitCount,
                response.getEntry().size(),
                "ill-formed entries must still produce a response entry (lax validation)");
    }

    // ---------------------------------------------------------------------------------------
    // 4) Validation of single resources
    // ---------------------------------------------------------------------------------------

    /// A single well-formed resource validates into a single OperationOutcome.
    @Test
    @Order(4)
    void validateSingleResource_wellFormed_returnsOperationOutcome() throws Throwable {
        var bytes = loadResource("fhir/us-core/Patient-example.json");
        var options = new FhirValidationRequestOptions();
        options.setDisableTerminology(true);

        var result = validator.validateBytes(bytes, configuration, options);

        var outcome = parseR5OperationOutcome(result.getResourceBytes());
        assertNotNull(outcome, "single-resource validation must return an OperationOutcome");
        assertEquals("OperationOutcome", outcome.fhirType());
        assertTrue(outcome.hasIssue(), "OperationOutcome must contain at least one issue (incl. the all-ok note)");
        assertFalse(
                hasInternalException(result.getMessages()),
                "a well-formed resource must not trigger an internal exception");
    }

    /// A malformed single resource is handled gracefully: the validator returns an
    /// OperationOutcome and records the failure instead of throwing.
    @Test
    @Order(5)
    void validateSingleResource_malformed_isHandledGracefully() throws Throwable {
        var bytes = "{ this is not valid FHIR JSON ".getBytes(StandardCharsets.UTF_8);
        var options = new FhirValidationRequestOptions();
        options.setDisableTerminology(true);

        var result = validator.validateBytes(bytes, configuration, options);

        assertNotNull(result);
        var outcome = parseR5OperationOutcome(result.getResourceBytes());
        assertNotNull(outcome, "even on failure the result must be a parseable OperationOutcome");
        boolean hasError = outcome.getIssue().stream()
                .anyMatch(i -> i.getSeverity() == org.hl7.fhir.r5.model.OperationOutcome.IssueSeverity.ERROR
                        || i.getSeverity() == org.hl7.fhir.r5.model.OperationOutcome.IssueSeverity.FATAL);
        assertTrue(hasError, "malformed input must be reported as an error/fatal issue, not thrown");
    }

    // ---------------------------------------------------------------------------------------
    // 5) Validation of Bundles (per-entry outcome and status)
    // ---------------------------------------------------------------------------------------

    /// A batch bundle yields a batch-response whose per-entry status reflects each resource's
    /// validity: a valid resource -> 200, an invalid one -> 400 (terminology-independent).
    @Test
    @Order(6)
    void validateBundle_perEntryStatusReflectsValidity() throws Throwable {
        var bundleJson = """
                {
                  "resourceType": "Bundle",
                  "type": "batch",
                  "entry": [
                    { "fullUrl": "urn:uuid:aaaaaaaa-0000-0000-0000-000000000001",
                      "resource": { "resourceType": "Patient" } },
                    { "fullUrl": "urn:uuid:bbbbbbbb-0000-0000-0000-000000000002",
                      "resource": { "resourceType": "Patient", "birthDate": "not-a-date" } }
                  ]
                }
                """;
        var options = new FhirValidationRequestOptions();
        options.setDisableTerminology(true);

        var result = validator.validateBundle(bundleJson.getBytes(StandardCharsets.UTF_8), configuration, options);
        var response = parseR4Bundle(result.getResourceBytes());

        assertEquals(org.hl7.fhir.r4.model.Bundle.BundleType.BATCHRESPONSE, response.getType());
        assertEquals(2, response.getEntry().size());
        for (var e : response.getEntry()) {
            assertEquals(
                    "OperationOutcome",
                    e.getResponse().getOutcome().fhirType(),
                    "every entry must carry an OperationOutcome");
        }
        assertEquals(
                "200",
                response.getEntry().get(0).getResponse().getStatus(),
                "a valid base resource must be reported as 200");
        assertEquals(
                "400",
                response.getEntry().get(1).getResponse().getStatus(),
                "a resource with an invalid date must be reported as 400");
    }

    // ---------------------------------------------------------------------------------------
    // 2) Validation WITH a terminology server
    // ---------------------------------------------------------------------------------------

    /// Validates a coded resource against the configured terminology server. Because JUnit test
    /// mode disables the terminology engine in the application, this test builds its own
    /// TX-enabled engine and its own {@link FhirValidator} around it, instead of using the
    /// app's autowired (TX-disabled-under-test) instance. It is skipped when the server is
    /// unreachable (e.g. on a CI runner without network access to it).
    @Test
    @Order(7)
    void validateWithTerminologyServer_usesConfiguredTxServer() throws Throwable {
        var txServer = configuration.getTxServer();
        Assumptions.assumeTrue(txServer != null && !txServer.isBlank(), "no terminology server configured");
        // Probe with the JVM's normal truststore: this succeeds only when the server is reachable
        // AND its certificate is trusted the same way HAPI's okhttp client will trust it. So the
        // test runs where TX is properly reachable (prod/CI with the CA installed) and cleanly
        // skips otherwise, instead of failing on a PKIX path error.
        Assumptions.assumeTrue(
                isReachable(txServer), "terminology server not reachable / certificate not trusted: " + txServer);

        // Build a real TX-connected engine and a dedicated validator around it.
        // (Reaching this point already proves the server answered; building the engine connects to it.)
        ValidationEngine txEngine = buildValidationEngine(true);
        var txValidator = new FhirValidator(new ValidationEnginePool(List.of(txEngine)));

        var bytes = loadResource("fhir/us-core/Observation-blood-pressure.json");
        var options = new FhirValidationRequestOptions();
        options.setDisableTerminology(false); // terminology checks enabled

        var result = txValidator.validateBytes(bytes, configuration, options);

        assertNotNull(result);
        assertNotNull(
                parseR5OperationOutcome(result.getResourceBytes()),
                "TX validation must produce a parseable OperationOutcome");
        assertFalse(
                hasInternalException(result.getMessages()),
                "TX-enabled validation must not throw an internal exception");

        long errors =
                result.getMessages().stream().filter(ValidationMessage::isError).count();
        log.info("[with-tx] blood pressure observation validated against {}: {} error(s)", txServer, errors);
    }

    @Test
    @Order(8)
    void validateBundle_checkPerformance() throws Throwable {
        var bundleBytes = loadResource(SYNTHETIC_BUNDLE);
        var options = new FhirValidationRequestOptions();
        options.setDisableTerminology(false);
        var j = 10;
        long start = System.currentTimeMillis();
        for (var i = 0; i < j; i++) {
            var result = validator.validateBundle(bundleBytes, configuration, options);
        }
        long finish = System.currentTimeMillis();
        long timeElapsed = finish - start;
        log.info("{} iterations took {} ms", j, timeElapsed);
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private static byte[] loadResource(String relativePath) throws Exception {
        return Files.readAllBytes(Paths.get("src/test/resources", relativePath));
    }

    private static org.hl7.fhir.r5.model.OperationOutcome parseR5OperationOutcome(byte[] bytes) throws Exception {
        return (org.hl7.fhir.r5.model.OperationOutcome) new org.hl7.fhir.r5.formats.JsonParser().parse(bytes);
    }

    private static org.hl7.fhir.r4.model.Bundle parseR4Bundle(byte[] bytes) throws Exception {
        return (org.hl7.fhir.r4.model.Bundle) new org.hl7.fhir.r4.formats.JsonParser().parse(bytes);
    }

    private static boolean hasInternalException(List<ValidationMessage> messages) {
        return messages.stream().anyMatch(m -> m.getType() == ValidationMessage.IssueType.EXCEPTION);
    }

    private static boolean isReachable(String txServer) {
        try {
            var url = txServer.endsWith("/") ? txServer + "metadata" : txServer + "/metadata";
            var client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(8))
                    .build();
            var request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() >= 200 && response.statusCode() < 500;
        } catch (Exception e) {
            log.warn("Terminology server reachability check failed: {}", e.toString());
            return false;
        }
    }

    /// Builds a validation engine the same way the application does, so the with-TX test can
    /// obtain a genuinely terminology-enabled engine (the application disables it under JUnit).
    private ValidationEngine buildValidationEngine(boolean withTx) throws Exception {
        var sv = configuration.getSv();
        var igs = new ArrayList<String>();
        if (configuration.getIg() != null) {
            for (String ig : configuration.getIg()) {
                if (ig != null) igs.add(ig);
            }
        }
        var engineParameters = new ValidationEngineParameters()
                .setSv(sv)
                .setNoEcosystem(true)
                .setDisableDefaultResourceFetcher(true)
                .setTxServer(withTx ? configuration.getTxServer() : null);
        engineParameters.setIgs(igs);

        var validatorParameters = new InstanceValidatorParameters().setAllowExampleUrls(true);

        var service = new ValidationService(new org.hl7.fhir.services.renderers.RendererFactory());
        var definitions = VersionUtilities.packageForVersion(sv) + "#" + VersionUtilities.getCurrentVersion(sv);
        var engine = service.initializeValidator(
                engineParameters, validatorParameters, definitions, new TimeTracker(), List.of());
        engine.prepare();
        FhirValidatorApplication.warmUpInvariantExpressions(engine);
        return engine;
    }
}
