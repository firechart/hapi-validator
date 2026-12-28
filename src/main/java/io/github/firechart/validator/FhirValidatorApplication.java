package io.github.firechart.validator;

import io.opentelemetry.api.OpenTelemetry;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.services.renderers.RendererFactory;
import org.hl7.fhir.standalone.context.ContextUtilities;
import org.hl7.fhir.utilities.TimeTracker;
import org.hl7.fhir.utilities.UserDataNames;
import org.hl7.fhir.utilities.VersionUtilities;
import org.hl7.fhir.utilities.logging.ILoggingService;
import org.hl7.fhir.validation.ValidationEngine;
import org.hl7.fhir.validation.instance.utils.FHIRPathExpressionFixer;
import org.hl7.fhir.validation.service.model.InstanceValidatorParameters;
import org.hl7.fhir.validation.service.model.ValidationEngineParameters;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@Slf4j
public class FhirValidatorApplication {

    private final ValidationEnginePool enginePool;
    FhirValidatorConfiguration configuration;

    public FhirValidatorApplication(@Autowired FhirValidatorConfiguration configuration) throws Exception {
        this.configuration = configuration;
        // Before the engines are created: they download the FHIR packages over HTTPS.
        configureInsecureTls(
                Boolean.TRUE.equals(configuration.trustAllCertificates),
                Boolean.TRUE.equals(configuration.disableHostnameVerifier));
        this.enginePool = initializeEnginePool();
    }

    /// Whether the application runs under JUnit; no terminology server is then used, so that the
    /// tests do not depend on one.
    ///
    /// The answer is worked out once, on the first call, from the call stack of the calling thread,
    /// and is the same for every later call from any thread. The first call comes from the startup
    /// of the application (or from the test base class), which under JUnit runs on a JUnit thread.
    public static boolean isTestMode() {
        return TestMode.VALUE;
    }

    /// Initialized by the JVM on first use, exactly once and thread-safely.
    private static final class TestMode {
        static final boolean VALUE = calledFromJUnit();

        private static boolean calledFromJUnit() {
            for (StackTraceElement s : Thread.currentThread().getStackTrace()) {
                if (s.getClassName().contains("junit")) {
                    return true;
                }
            }
            return false;
        }
    }

    public static void redirectStdStreamsToLog(boolean redirect) {
        if (redirect) {
            System.setOut(new FhirLogPrintStream(System.out, false));
            System.setErr(new FhirLogPrintStream(System.err, true));
        }
    }

    /// Turns off the TLS checks for the HTTPS connections of the JVM (the package registries, the
    /// terminology server), each only when its setting asks for it; both are off by default. Meant
    /// only for testing against servers with self-signed certificates: either one allows a
    /// machine-in-the-middle attack. Prefer a truststore with the certificates of those servers.
    ///
    /// @param trustAllCertificates    `validator.trust-all-certificates`: accept any server certificate
    /// @param disableHostnameVerifier `validator.disable-hostname-verifier`: accept a certificate
    ///                                issued for another host name
    static void configureInsecureTls(boolean trustAllCertificates, boolean disableHostnameVerifier) throws Exception {
        if (trustAllCertificates) {
            log.warn("TLS certificate verification is DISABLED (validator.trust-all-certificates). "
                    + "This is insecure and must not be used in production.");
            TrustManager[] trustAllCerts = new TrustManager[] {
                new X509TrustManager() {
                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }

                    @Override
                    public void checkClientTrusted(X509Certificate[] certs, String authType) {
                        // Trusts every client
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] certs, String authType) {
                        // Trusts every server
                    }
                }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAllCerts, new java.security.SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
        }
        if (disableHostnameVerifier) {
            log.warn("TLS host name verification is DISABLED (validator.disable-hostname-verifier). "
                    + "This is insecure and must not be used in production.");
            HttpsURLConnection.setDefaultHostnameVerifier((hostname, session) -> true);
        }
    }

    static void main(String[] args) throws Exception {
        FhirValidatorApplication.redirectStdStreamsToLog(true);
        SpringApplication.run(FhirValidatorApplication.class, args);
    }

    /// {@code InstanceValidator.checkInvariant} parses each FHIRPath invariant expression once
    /// and caches the resulting {@link org.hl7.fhir.services.fhirpath.ExpressionNode} as userData
    /// directly on the shared {@code ElementDefinitionConstraintComponent} - but only on first
    /// use. {@link ValidationEngine#prepare} doesn't pre-populate that cache, so whichever
    /// resource happens to be the first one validated against a given profile (and its nested
    /// extensions) pays the full parse cost for every unique invariant expression in that
    /// profile's tree. Pre-parsing every constraint here, once, up front, moves that cost to
    /// startup instead of onto whichever request is unlucky enough to be first.
    public static void warmUpInvariantExpressions(ValidationEngine validationEngine) {
        var fpe = validationEngine.getFhirPathEngine();
        var version = validationEngine.getVersion();
        int parsed = 0;
        int failed = 0;
        for (var sd : new ContextUtilities(validationEngine.getContext()).allStructures()) {
            if (!sd.hasSnapshot()) {
                continue;
            }
            for (var ed : sd.getSnapshot().getElementList()) {
                for (var inv : ed.getConstraintList()) {
                    if (!inv.hasExpression() || inv.getUserData(UserDataNames.validator_expression_cache) != null) {
                        continue;
                    }
                    try {
                        var expr = FHIRPathExpressionFixer.fixExpr(inv.getExpression(), inv.getKey(), version);
                        inv.setUserData(UserDataNames.validator_expression_cache, fpe.parse(expr));
                        parsed++;
                    } catch (Exception e) {
                        failed++;
                    }
                }
            }
        }
        log.info("Pre-parsed {} FHIRPath invariant expression(s) during warm-up ({} failed)", parsed, failed);
    }

    /// Exposes the pool of fully warmed-up {@link ValidationEngine} instances as a Spring-managed
    /// singleton so it can be injected wherever validation is performed (see {@link FhirValidator}).
    @Bean
    public ValidationEnginePool validationEnginePool() {
        return enginePool;
    }

    /// Traces and metrics of the validation. The starter provides the {@link OpenTelemetry} bean;
    /// with {@code otel.sdk.disabled=true} it is a no-op.
    @Bean
    public ValidationTelemetry validationTelemetry(OpenTelemetry openTelemetry, ValidationEnginePool pool) {
        var telemetry = new ValidationTelemetry(openTelemetry);
        telemetry.observe(openTelemetry, pool);
        return telemetry;
    }

    private ValidationEngine createValidationEngine(ILoggingService loggingService, String fhirVersion, boolean withTx)
            throws Exception {
        // Engine-level parameters (FHIR version, IGs to load, terminology server).
        // disableDefaultResourceFetcher: without this, HAPI installs StandAloneValidatorFetcher,
        // which calls out to http://hl7.org/fhir/mappingspaces.json over the public internet the
        // first time it validates a "uri"-typed primitive (e.g. any Extension.url). In a network
        // that can't reach hl7.org, every such validation blocks on a failing HTTP connect - a
        // multi-second cost on resources with several extensions. We only ever validate against
        // locally-loaded IGs, so this fetcher's internet fallback is never needed.
        var engineParameters = new ValidationEngineParameters()
                .setSv(fhirVersion)
                .setNoEcosystem(true)
                .setDisableDefaultResourceFetcher(true);

        var igs = new ArrayList<String>();
        if (configuration.ig != null) {
            for (String ig : configuration.ig) {
                if (ig != null) {
                    igs.add(ig);
                }
            }
        }
        engineParameters.setIgs(igs);
        if (configuration.sct != null && !configuration.sct.isBlank()) {
            engineParameters.setSnomedCT(configuration.sct.trim());
        }

        if (withTx) {
            engineParameters.setTxServer(configuration.txServer);
            if (configuration.txLog != null) {
                engineParameters.setTxLog(configuration.txLog);
            }
            if (configuration.txCache != null) {
                engineParameters.setTxCache(configuration.txCache);
            }
        } else {
            engineParameters.setTxServer(null);
        }

        // Instance-validator parameters. These are only the engine's fallback defaults; every
        // real request builds its own InstanceValidatorParameters in FhirValidator.configure(),
        // so per-request values (terminology, level, profiles) are never read from here.
        var validatorParameters = new InstanceValidatorParameters();
        validatorParameters.setAllowExampleUrls(!Boolean.FALSE.equals(configuration.allowExampleUrls));
        validatorParameters.setUnknownCodeSystemsCauseErrors(
                Boolean.TRUE.equals(configuration.unknownCodeSystemsCauseErrors));

        // ValidationService's no-arg constructor was removed in HAPI 6.9+; we don't use IG
        // rendering or a session cache, so a plain default RendererFactory is enough.
        // The lenient service logs and leaves out a package that cannot be loaded, instead of
        // failing the startup.
        var validationService = new LenientValidationService(new RendererFactory());
        var engineDefinitions =
                VersionUtilities.packageForVersion(fhirVersion) + "#" + VersionUtilities.getCurrentVersion(fhirVersion);

        // The trailing list is the sources to validate (unused here - validation is driven
        // per request); IGs are loaded from engineParameters.getIgs().
        var validationEngine = validationService.initializeValidator(
                engineParameters, validatorParameters, engineDefinitions, new TimeTracker(), List.of());

        validationEngine.getContext().setLogger(loggingService);
        // Constant across all requests; set once here rather than on every call, since the
        // engine is now a single shared instance used by all concurrent requests.
        validationEngine.setDisplayWarnings(false);
        if (configuration.language != null && !configuration.language.isBlank()) {
            validationEngine.setLanguage(configuration.language);
        }

        // Eagerly generates snapshots for every StructureDefinition loaded from the IGs above.
        // This is the warm-up step: HAPI's own context-copy code notes that on-demand snapshot
        // generation is not thread-safe, so doing it now (single-threaded, before any request
        // traffic) is what makes sharing this one engine across concurrent requests safe.
        validationEngine.prepare();

        var structureCount = new ContextUtilities(validationEngine.getContext())
                .allStructures()
                .size();
        log.info(
                "Warmed up {} structure definition(s) from {} implementation guide(s): {}",
                structureCount,
                igs.size(),
                igs);

        warmUpInvariantExpressions(validationEngine);
        // NamingSystem URL lookups no longer need a separate warm-up step: as of HAPI 6.10.x,
        // CanonicalResourceManager indexes them eagerly as resources are loaded (see()/addToMap()),
        // rather than lazily building a map on first reference validation. The old warmUpNamingSystemUrlMap()
        // hack (BaseWorkerContext.getNSUrlMap()) no longer exists in this HAPI version.

        return validationEngine;
    }

    private ValidationEnginePool initializeEnginePool() throws Exception {
        log.info("Start initializing the validation engine pool");
        try {
            var loggingService = new FhirLoggingService();
            var fhirVersion = configuration.getSv();

            // Normalize empty strings to null once before any engine is created.
            if (configuration.txServer != null && configuration.txServer.isEmpty()) configuration.txServer = null;
            if (configuration.txLog != null && configuration.txLog.isEmpty()) configuration.txLog = null;
            if (configuration.txCache != null && configuration.txCache.isEmpty()) configuration.txCache = null;

            var testMode = isTestMode();
            boolean withTx = !testMode && configuration.txServer != null;

            int poolSize = Runtime.getRuntime().availableProcessors();
            if (configuration.poolSize != null) {
                poolSize = configuration.poolSize;
            }
            log.info(
                    "Initializing {} validation engine(s) ({} CPU core(s) available)",
                    poolSize,
                    Runtime.getRuntime().availableProcessors());

            var engines = new ArrayList<ValidationEngine>();
            for (int i = 0; i < poolSize; i++) {
                log.info("Initializing validation engine {}/{}", i + 1, poolSize);
                if (i > 0 && !Boolean.FALSE.equals(configuration.cloneEngines)) {
                    // The copy has its own context (indexes, locks) and shares the loaded resources.
                    engines.add(new ValidationEngine(engines.getFirst()));
                } else {
                    engines.add(createValidationEngine(loggingService, fhirVersion, withTx));
                }
            }

            log.info("Validation engine pool initialized ({} engines)", poolSize);
            log.info("FHIR version: {}", fhirVersion);
            log.info("Tx server: {}", configuration.txServer);
            log.info("Tx log: {}", configuration.txLog);

            int queueSize = configuration.queueSize != null
                    ? configuration.queueSize
                    : poolSize * ValidationEnginePool.DEFAULT_QUEUE_PER_ENGINE;
            var acquireTimeout = configuration.acquireTimeout != null
                    ? configuration.acquireTimeout
                    : ValidationEnginePool.DEFAULT_ACQUIRE_TIMEOUT;
            log.info("Queue size: {}, acquire timeout: {}", queueSize, acquireTimeout);

            return new ValidationEnginePool(engines, queueSize, acquireTimeout);
        } catch (Exception ex) {
            log.error("Failed to initialize validation engine pool", ex);
            throw ex;
        }
    }
}
