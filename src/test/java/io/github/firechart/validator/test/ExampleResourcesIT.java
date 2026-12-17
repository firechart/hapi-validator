package io.github.firechart.validator.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.firechart.validator.FhirOperations;
import io.github.firechart.validator.FhirUtil;
import io.github.firechart.validator.FhirValidationRequestOptions;
import java.io.File;
import java.nio.file.Files;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.utilities.validation.ValidationMessage;
import org.junit.jupiter.api.Test;

/// Console-mode validation of the example data shipped under src/test/resources/fhir:
///  - `us-core`: the examples published with the US Core implementation guide;
///  - `ips`: the examples published with the International Patient Summary guide;
///  - `synthetic`: synthetic patient records (transaction Bundles of base FHIR R4 resources).
///
/// These tests do not assert that the examples are error-free (that depends on the loaded
/// guides and on terminology), only that the validator handles every one of them: it returns a
/// parseable OperationOutcome (or batch-response Bundle) and never fails with an internal
/// exception. Runs against the single, warmed-up {@link ConsoleTestBase#validator}.
@Slf4j
class ExampleResourcesIT extends ConsoleTestBase {

    private static final String US_CORE_DIR = "src/test/resources/fhir/us-core";
    private static final String IPS_DIR = "src/test/resources/fhir/ips";
    private static final String SYNTHETIC_DIR = "src/test/resources/fhir/synthetic";

    @Test
    void validateUsCoreExamples_producesOutcomeForEveryResource() throws Exception {
        validateEachResource(US_CORE_DIR);
    }

    @Test
    void validateIpsExamples_producesOutcomeForEveryResource() throws Exception {
        validateEachResource(IPS_DIR);
    }

    /// Splits every synthetic patient Bundle and validates it entry by entry, as the
    /// `$validate-bundle` endpoint does.
    @Test
    void validateSyntheticBundles_producesOutcomeForEveryEntry() throws Exception {
        var bundles = listJsonFiles(SYNTHETIC_DIR);
        assertFalse(bundles.isEmpty(), "expected example Bundles under " + SYNTHETIC_DIR);

        for (var file : bundles) {
            var bytes = Files.readAllBytes(file.toPath());
            var splitCount = FhirUtil.splitBundle(bytes).size();
            var options = new FhirValidationRequestOptions();
            options.setDisableTerminology(true);

            var result = validator.validateBundle(bytes, configuration, options);

            var response = (org.hl7.fhir.r4.model.Bundle)
                    new org.hl7.fhir.r4.formats.JsonParser().parse(result.getResourceBytes());
            assertEquals(
                    org.hl7.fhir.r4.model.Bundle.BundleType.BATCHRESPONSE,
                    response.getType(),
                    "response must be a batch-response for " + file.getName());
            assertEquals(
                    splitCount,
                    response.getEntry().size(),
                    "response entry count must equal the request entry count for " + file.getName());
            for (var entry : response.getEntry()) {
                assertTrue(
                        entry.hasResponse() && entry.getResponse().hasOutcome(),
                        "every response entry must carry an OperationOutcome in " + file.getName());
            }
            log.info("[synthetic] {}: {} entries validated", file.getName(), splitCount);
        }
    }

    /// The OperationDefinitions this service publishes must themselves be valid FHIR.
    @Test
    void ownOperationDefinitions_areValid() throws Exception {
        for (var definition : FhirOperations.all()) {
            var bytes = new org.hl7.fhir.r4.formats.JsonParser().composeBytes(definition);
            var options = new FhirValidationRequestOptions();
            options.setDisableTerminology(true);

            var result = validator.validateBytes(bytes, configuration, options);

            var errors = result.getMessages().stream()
                    .filter(ValidationMessage::isError)
                    .map(ValidationMessage::summary)
                    .toList();
            assertTrue(errors.isEmpty(), "OperationDefinition/" + definition.getIdPart() + " has errors: " + errors);
        }
    }

    private static void validateEachResource(String dir) throws Exception {
        var resources = listJsonFiles(dir);
        assertFalse(resources.isEmpty(), "expected example resources under " + dir);

        for (File file : resources) {
            var bytes = Files.readAllBytes(file.toPath());
            var options = new FhirValidationRequestOptions();
            options.setDisableTerminology(true);

            var result = validator.validateBytes(bytes, configuration, options);

            assertNotNull(result, "result must not be null for " + file.getName());
            assertNotNull(result.getResourceBytes(), "OperationOutcome bytes must not be null for " + file.getName());
            var outcome = parseR5OperationOutcome(result.getResourceBytes());
            assertNotNull(outcome, "result must be a parseable OperationOutcome for " + file.getName());
            assertEquals("OperationOutcome", outcome.fhirType());
            assertTrue(outcome.hasIssue(), "OperationOutcome must contain at least one issue (incl. the all-ok note)");
            assertFalse(
                    hasInternalException(result.getMessages()),
                    "validator threw an internal exception for " + file.getName());

            long errors = result.getMessages().stream()
                    .filter(ValidationMessage::isError)
                    .count();
            log.info("[{}] {}: {} error(s)", file.getParentFile().getName(), file.getName(), errors);
        }
    }
}
