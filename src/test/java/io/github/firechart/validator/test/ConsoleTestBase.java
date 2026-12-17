package io.github.firechart.validator.test;

import io.github.firechart.validator.FhirLoggingService;
import io.github.firechart.validator.FhirValidator;
import io.github.firechart.validator.FhirValidatorApplication;
import io.github.firechart.validator.FhirValidatorConfiguration;
import io.github.firechart.validator.ValidationEnginePool;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.utilities.TimeTracker;
import org.hl7.fhir.utilities.VersionUtilities;
import org.hl7.fhir.utilities.validation.ValidationMessage;
import org.hl7.fhir.validation.ValidationEngine;
import org.hl7.fhir.validation.service.ValidationService;
import org.hl7.fhir.validation.service.model.InstanceValidatorParameters;
import org.hl7.fhir.validation.service.model.ValidationEngineParameters;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.yaml.snakeyaml.Yaml;

/// Base class for "console mode" tests: builds and warms up the FHIR validation engine directly
/// from {@code application.yaml}, the same way {@link FhirValidatorApplication} does on startup,
/// but without bringing up a Spring Boot {@code ApplicationContext} or any web infrastructure.
///
/// {@link #startup()} is a JUnit 5 {@code @BeforeAll} fixture method - the equivalent of NUnit's
/// {@code [OneTimeSetUp]}: it runs exactly once before any test method in a concrete subclass,
/// and the resulting {@link #validator} is then shared/reused by every test method in that class
/// (mirrors {@code [OneTimeTearDown]} via {@link #shutdown()}). Subclasses don't repeat the
/// IG-loading/warm-up cost per test method; they just call {@code validator.validateBytes(...)}.
@Slf4j
public abstract class ConsoleTestBase {

    private static final Path APPLICATION_YAML_PATH = Path.of("src/main/resources/application.yaml");

    protected static FhirValidatorConfiguration configuration;
    protected static FhirValidator validator;

    @BeforeAll
    static void startup() throws Exception {
        log.info("ConsoleTestBase: initializing console-mode validation engine from {}", APPLICATION_YAML_PATH);

        configuration = loadConfiguration();
        var engine = buildValidationEngine(configuration);
        validator = new FhirValidator(new ValidationEnginePool(List.of(engine)));

        log.info(
                "ConsoleTestBase: validation engine ready (sv={}, igs={}, txServer={})",
                configuration.getSv(),
                configuration.getIg().size(),
                configuration.getTxServer());
    }

    @AfterAll
    static void shutdown() {
        validator = null;
        configuration = null;
    }

    /// Reads the {@code validator.*} section of application.yaml into a {@link FhirValidatorConfiguration},
    /// the same properties Spring Boot would otherwise bind via {@code @ConfigurationProperties}.
    @SuppressWarnings("unchecked")
    private static FhirValidatorConfiguration loadConfiguration() throws Exception {
        Map<String, Object> root;
        try (InputStream in = Files.newInputStream(APPLICATION_YAML_PATH)) {
            root = new Yaml().load(in);
        }
        var section = (Map<String, Object>) root.get("validator");
        if (section == null) {
            throw new IllegalStateException("No 'validator' section found in " + APPLICATION_YAML_PATH);
        }

        var config = new FhirValidatorConfiguration();
        config.setSv((String) section.get("sv"));

        var igs = new ArrayList<String>();
        var igList = (List<Object>) section.get("ig");
        if (igList != null) {
            for (var ig : igList) {
                if (ig != null) {
                    igs.add(String.valueOf(ig));
                }
            }
        }
        config.setIg(igs);

        config.setTxServer((String) section.get("tx-server"));
        config.setTxLog((String) section.get("tx-log"));
        config.setTxCache((String) section.get("tx-cache"));
        var stripNarrative = section.get("strip-narrative");
        config.setStripNarrative(stripNarrative == null ? Boolean.TRUE : (Boolean) stripNarrative);

        return config;
    }

    /// Builds and warms up a {@link ValidationEngine} the same way {@link FhirValidatorApplication}
    /// does on startup (load IGs, generate snapshots up front). Terminology is disabled when running
    /// under JUnit (same {@link FhirValidatorApplication#isTestMode()} check the real app uses), so
    /// console-mode test runs never depend on reaching a real terminology server over the network.
    private static ValidationEngine buildValidationEngine(FhirValidatorConfiguration configuration) throws Exception {
        var sv = configuration.getSv();
        var withTx = !FhirValidatorApplication.isTestMode()
                && configuration.getTxServer() != null
                && !configuration.getTxServer().isBlank();

        var engineParameters = new ValidationEngineParameters()
                .setSv(sv)
                .setNoEcosystem(true)
                // Avoids StandAloneValidatorFetcher's http://hl7.org/fhir/mappingspaces.json
                // network fallback (see FhirValidatorApplication.createValidationEngine for why).
                .setDisableDefaultResourceFetcher(true)
                .setTxServer(withTx ? configuration.getTxServer() : null);

        var igs = new ArrayList<String>();
        if (configuration.getIg() != null) {
            for (var ig : configuration.getIg()) {
                if (ig != null) {
                    igs.add(ig);
                }
            }
        }
        engineParameters.setIgs(igs);

        if (withTx) {
            if (configuration.getTxLog() != null && !configuration.getTxLog().isBlank()) {
                engineParameters.setTxLog(configuration.getTxLog());
            }
            if (configuration.getTxCache() != null
                    && !configuration.getTxCache().isBlank()) {
                engineParameters.setTxCache(configuration.getTxCache());
            }
        }

        var validatorParameters = new InstanceValidatorParameters().setAllowExampleUrls(true);

        var validationService = new ValidationService(new org.hl7.fhir.services.renderers.RendererFactory());
        var definitions = VersionUtilities.packageForVersion(sv) + "#" + VersionUtilities.getCurrentVersion(sv);

        var engine = validationService.initializeValidator(
                engineParameters, validatorParameters, definitions, new TimeTracker(), List.of());

        engine.getContext().setLogger(new FhirLoggingService());
        engine.setDisplayWarnings(false);
        engine.prepare();
        FhirValidatorApplication.warmUpInvariantExpressions(engine);

        return engine;
    }

    // ---------------------------------------------------------------------------------------
    // Shared helpers for descendant console-mode test classes
    // ---------------------------------------------------------------------------------------

    protected static List<java.io.File> listJsonFiles(String relativeDir) throws Exception {
        var result = new ArrayList<java.io.File>();
        var dir = Path.of(relativeDir);
        if (!Files.isDirectory(dir)) {
            return result;
        }
        try (var paths = Files.walk(dir)) {
            paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().toLowerCase().endsWith(".json"))
                    .map(Path::toFile)
                    .forEach(result::add);
        }
        return result;
    }

    protected static org.hl7.fhir.r5.model.OperationOutcome parseR5OperationOutcome(byte[] bytes) throws Exception {
        return (org.hl7.fhir.r5.model.OperationOutcome) new org.hl7.fhir.r5.formats.JsonParser().parse(bytes);
    }

    protected static boolean hasInternalException(List<ValidationMessage> messages) {
        return messages.stream().anyMatch(m -> m.getType() == ValidationMessage.IssueType.EXCEPTION);
    }
}
