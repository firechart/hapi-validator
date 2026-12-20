package io.github.firechart.validator;

import io.opentelemetry.context.Context;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.hl7.fhir.model.core.StructureDefinition;
import org.hl7.fhir.model.utilities.formats.FhirFormat;
import org.hl7.fhir.r4.formats.IParser;
import org.hl7.fhir.r4.formats.JsonParser;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.CodeType;
import org.hl7.fhir.r4.model.IntegerType;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.hl7.fhir.utilities.VersionUtilities;
import org.hl7.fhir.utilities.validation.ValidationMessage;
import org.hl7.fhir.validation.ValidationEngine;
import org.hl7.fhir.validation.instance.InstanceValidator;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/// Performs FHIR validation by acquiring a {@link ValidationEngine} from the pool for each
/// request and releasing it when done.
///
/// Each engine in the pool owns its own {@link org.hl7.fhir.standalone.context.SimpleWorkerContext},
/// eliminating the lock contention that occurs when many threads share a single context.
/// Per-request behaviour (terminology on/off, profile list, minimum issue level) is applied
/// to a fresh {@link InstanceValidator} obtained from the acquired engine, so per-request
/// state can never leak between requests or engines.
@Slf4j
@Component
public class FhirValidator {

    private final ValidationEnginePool enginePool;
    private final ValidationTelemetry telemetry;

    /// A validator without telemetry.
    public FhirValidator(ValidationEnginePool enginePool) {
        this(enginePool, ValidationTelemetry.noop());
    }

    @Autowired
    public FhirValidator(ValidationEnginePool enginePool, ValidationTelemetry telemetry) {
        this.enginePool = enginePool;
        this.telemetry = telemetry;
    }

    /// Waits for an engine; the wait is a span of its own and goes into the acquire metric.
    private ValidationEngine acquire(String operation) throws InterruptedException {
        long start = System.nanoTime();
        var span = telemetry.startAcquire();
        Throwable failure = null;
        try {
            return enginePool.acquire();
        } catch (InterruptedException | RuntimeException e) {
            failure = e;
            throw e;
        } finally {
            telemetry.endAcquire(span, start, operation, failure);
        }
    }

    private static long count(List<ValidationMessage> messages, ValidationMessage.IssueSeverity severity) {
        return messages.stream().filter(m -> m.getLevel() == severity).count();
    }

    ///  Should be in sync with org.hl7.fhir.validation.ValidatorUtils
    protected static List<ValidationMessage> removeDuplicates(List<ValidationMessage> messages) {
        List<ValidationMessage> uniqueMessages = new ArrayList<>();

        for (ValidationMessage e : messages) {
            if (!uniqueMessages.contains(e)) {
                uniqueMessages.add(e);
            }
        }

        return uniqueMessages;
    }

    /// Whether the narrative is taken out when the request does not say (see
    /// {@link FhirValidatorConfiguration#stripNarrative}).
    public static boolean stripNarrative(FhirValidatorConfiguration configuration) {
        return !Boolean.FALSE.equals(configuration.getStripNarrative());
    }

    /// The suffix of the id of the invariant "a resource should have narrative for robust
    /// management" ({@code text.div.exists()}), which every DomainResource is checked against.
    private static final String NARRATIVE_INVARIANT = "#dom-6";

    /// Removes the complaint that the resource has no narrative. Called when the resource had one
    /// and it was taken out before validation: the complaint is then about this service, not about
    /// the resource. Only the resource itself is concerned: contained resources are not touched,
    /// and are reported as the validator sees them.
    static void dropMissingNarrative(List<ValidationMessage> messages) {
        messages.removeIf(message -> message.getInvId() != null
                && message.getInvId().endsWith(NARRATIVE_INVARIANT)
                && message.getLocation() != null
                && message.getLocation().indexOf('.') < 0);
    }

    private static final String EXT_ISSUE_LINE = "http://hl7.org/fhir/StructureDefinition/operationoutcome-issue-line";
    private static final String EXT_ISSUE_COL = "http://hl7.org/fhir/StructureDefinition/operationoutcome-issue-col";
    private static final String EXT_ISSUE_MESSAGE_ID =
            "http://hl7.org/fhir/StructureDefinition/operationoutcome-message-id";

    /// Builds an R4 {@link OperationOutcome} directly from validation messages, without any
    /// intermediate R5 model or version conversion step.
    protected static OperationOutcome messagesToR4Outcome(List<ValidationMessage> messages) {
        var op = new OperationOutcome();
        for (var vm : removeDuplicates(messages)) {
            var issue = op.addIssue();
            issue.setSeverity(toR4Severity(vm.getLevel()));
            issue.setCode(toR4IssueType(vm.getType()));
            if (vm.getMessage() != null) {
                issue.getDetails().setText(vm.getMessage());
            }
            if (vm.getLocation() != null) {
                issue.addExpression(vm.getLocation());
                issue.addLocation(vm.getLocation());
            }
            // Where the issue is in the JSON that was sent (of the entry, for a Bundle), and which
            // message of the validator it is: the extensions the HL7 validator itself uses.
            if (vm.getLine() > 0) {
                issue.addExtension(EXT_ISSUE_LINE, new IntegerType(vm.getLine()));
                if (vm.getCol() > 0) {
                    issue.addExtension(EXT_ISSUE_COL, new IntegerType(vm.getCol()));
                }
            }
            if (vm.getMessageId() != null && !vm.getMessageId().isBlank()) {
                issue.addExtension(EXT_ISSUE_MESSAGE_ID, new CodeType(vm.getMessageId()));
            }
        }
        if (!op.hasIssue()) {
            op.addIssue()
                    .setSeverity(OperationOutcome.IssueSeverity.INFORMATION)
                    .setCode(OperationOutcome.IssueType.INFORMATIONAL)
                    .getDetails()
                    .setText("All OK");
        }
        return op;
    }

    private static OperationOutcome.IssueSeverity toR4Severity(ValidationMessage.IssueSeverity s) {
        if (s == null) return OperationOutcome.IssueSeverity.NULL;
        try {
            return OperationOutcome.IssueSeverity.valueOf(s.name());
        } catch (IllegalArgumentException e) {
            return OperationOutcome.IssueSeverity.NULL;
        }
    }

    private static OperationOutcome.IssueType toR4IssueType(ValidationMessage.IssueType t) {
        if (t == null) return OperationOutcome.IssueType.NULL;
        try {
            return OperationOutcome.IssueType.valueOf(t.name());
        } catch (IllegalArgumentException e) {
            return OperationOutcome.IssueType.NULL;
        }
    }

    public FhirValidationResult validateBundle(
            byte[] requestBundle, FhirValidatorConfiguration configuration, FhirValidationRequestOptions options)
            throws Exception {
        if (requestBundle == null || requestBundle.length == 0) {
            throw new IllegalArgumentException("Bundle cannot be null");
        }
        var entries = FhirUtil.splitBundle(requestBundle, stripNarrative(configuration));
        return validateBundle(entries, requestBundle.length, configuration, options);
    }

    /// Validates the entries of a Bundle that has been split already (see
    /// {@link FhirUtil#splitBundle}): all the work on the JSON of the request is done by then, so
    /// none of it happens while an engine is held.
    ///
    /// @param requestSize the size of the Bundle in bytes, for the telemetry
    public FhirValidationResult validateBundle(
            List<FhirEntryLax> entries,
            int requestSize,
            FhirValidatorConfiguration configuration,
            FhirValidationRequestOptions options)
            throws Exception {
        var sv = configuration.getSv();

        if (VersionUtilities.isR4Ver(sv)) {
            return validateBundleR4Lax(entries, requestSize, configuration, options);
        } else {
            throw new UnsupportedOperationException("Unsupported FHIR version: " + sv);
        }
    }

    /// Builds the per-request {@link InstanceValidator}. A fresh instance is created for every
    /// call (cheap - see {@link ValidationEngine#getValidator}); per-request options are applied
    /// here and nowhere else, so they can never leak between requests.
    ///
    /// {@code allowExampleUrls}/{@code unknownCodeSystemsCauseErrors} never vary per request, so
    /// they are set once as engine-level defaults (see the engine builders) rather than here.
    /// The per-request overrides are applied directly on the returned validator.
    private InstanceValidator configure(ValidationEngine engine, FhirValidationRequestOptions options)
            throws IOException {
        // Language. The locale of the messages belongs to the engine's context, which this request
        // owns until the engine is released. getValidator() applies the locale of the engine to
        // the context on every call, so it is set on the engine first - once per request, never
        // left over from the previous one. The context derives the display language it sends to
        // the terminology server from the same locale.
        var language = options.language != null ? options.language : engine.getLanguage();
        boolean hasLanguage = language != null && !language.isBlank();
        // English unless asked otherwise - not the locale of the machine the service runs on.
        engine.setLocale(hasLanguage ? Locale.forLanguageTag(language) : Locale.ENGLISH);

        InstanceValidator validator = engine.getValidator(FhirFormat.JSON);
        if (hasLanguage) {
            // The validation language (display names in terminology checks) belongs to the validator.
            validator.setValidationLanguage(language);
        }
        if (options.validationLevel != null) {
            validator.getSettings().setLevel(options.validationLevel);
        }
        if (options.disableTerminology) {
            validator.setNoTerminologyChecks(true);
        }
        validator.getSettings().setDisplayWarningMode(true);
        return validator;
    }

    /// Resolves the profiles of the request in the context of the given engine.
    ///
    /// {@link ValidationEngine#asSdList} reports an unknown profile with a {@link Error}, which no
    /// {@code catch (Exception)} sees and which would end the request with 500.
    ///
    /// @throws IllegalArgumentException if a profile is in none of the loaded implementation guides
    private static List<StructureDefinition> resolveProfiles(
            ValidationEngine engine, FhirValidationRequestOptions options) {
        var profiles = new ArrayList<StructureDefinition>();
        for (var url : options.profileList) {
            var profile = engine.getContext().fetchResource(StructureDefinition.class, url);
            if (profile == null) {
                throw new IllegalArgumentException("Unknown profile '" + url
                        + "': it is not available in any of the loaded implementation guides.");
            }
            profiles.add(profile);
        }
        return profiles;
    }

    /// Performs "lax" validation of individual entities
    /// within the Bundle. Bundle entries can be invalid (entry.resource can be undefined or
    /// can contain ill-formed elements).
    ///
    /// The number of entries in the request Bundle should be equal to the
    /// number of entries in the response Bundle.
    private FhirValidationResult validateBundleR4Lax(
            List<FhirEntryLax> entries,
            int requestSize,
            FhirValidatorConfiguration configuration,
            FhirValidationRequestOptions options)
            throws Exception {

        // One slot per entry: workers write only the slots of the entries they took, so the response
        // keeps the order of the request without any locking.
        var responseEntries = new Bundle.BundleEntryComponent[entries.size()];
        var nextEntry = new AtomicInteger();

        int maxEngines = configuration.bundleParallelism != null ? configuration.bundleParallelism : enginePool.size();
        maxEngines = Math.min(maxEngines, entries.size() / MIN_ENTRIES_PER_ENGINE);

        long start = System.nanoTime();
        var bundleSpan = telemetry.startBundle(entries.size(), requestSize, !options.disableTerminology);
        Throwable failure = null;
        var helpers = new ArrayList<Thread>();
        try (var scope = bundleSpan.makeCurrent()) {
            var engine = acquire(ValidationTelemetry.OPERATION_VALIDATE_BUNDLE);
            try {
                // Workers on other threads continue the trace and the log context of this request.
                var traceContext = Context.current();
                var logContext = MDC.getCopyOfContextMap();

                // Helpers take only engines that are free right now, and give them back as soon as
                // another request waits (see validateEntries): a bundle speeds up on an idle service
                // and falls back to one engine on a busy one.
                for (int i = 1; i < maxEngines; i++) {
                    var helperEngine = enginePool.tryAcquire();
                    if (helperEngine == null) break;
                    helpers.add(Thread.ofVirtual().name("bundle-helper-" + i).start(() -> {
                        if (logContext != null) MDC.setContextMap(logContext);
                        try {
                            validateEntries(
                                    helperEngine, options, entries, responseEntries, nextEntry, traceContext, true);
                        } catch (Throwable t) {
                            // The entries this helper did not finish are validated below.
                            log.warn("FhirValidator::validateBundleR4Lax - helper stopped: {}", String.valueOf(t));
                        } finally {
                            enginePool.release(helperEngine);
                            MDC.clear();
                        }
                    }));
                }

                String times;
                try {
                    times = validateEntries(engine, options, entries, responseEntries, nextEntry, traceContext, false);
                } finally {
                    for (var helper : helpers) {
                        joinUninterruptibly(helper);
                    }
                }
                // Entries that a failed helper took and did not finish.
                for (int i = 0; i < responseEntries.length; i++) {
                    if (responseEntries[i] == null) {
                        var validator = configure(engine, options);
                        responseEntries[i] =
                                validateEntry(validator, entries.get(i), i, resolveProfiles(engine, options), options);
                    }
                }

                log.info(
                        "FhirValidator::validateBundleR4Lax - {} entries, {} engine(s), {}",
                        entries.size(),
                        helpers.size() + 1,
                        times);

                var responseBundle = new Bundle();
                responseBundle.setType(Bundle.BundleType.BATCHRESPONSE);
                for (var responseEntry : responseEntries) {
                    responseBundle.addEntry(responseEntry);
                }
                var result = new FhirValidationResult();
                result.resourceBytes = new JsonParser().composeBytes(responseBundle);
                return result;
            } finally {
                enginePool.release(engine);
            }
        } catch (Exception | Error e) {
            failure = e;
            throw e;
        } finally {
            telemetry.endBundle(
                    bundleSpan, start, entries.size(), helpers.size() + 1, !options.disableTerminology, failure);
        }
    }

    /// A bundle gets one more engine for every this many entries; smaller bundles are not worth
    /// the cost of setting up another validator.
    private static final int MIN_ENTRIES_PER_ENGINE = 50;

    /// Validates entries with the given engine until none are left: takes the next entry that no
    /// other worker has taken and stores its response entry in the slot of that entry. A helper
    /// also stops as soon as another request waits for an engine.
    ///
    /// @param traceContext the trace context of the request; the worker gets a span of its own in it
    /// @return the timing report of the validator
    private String validateEntries(
            ValidationEngine engine,
            FhirValidationRequestOptions options,
            List<FhirEntryLax> entries,
            Bundle.BundleEntryComponent[] responseEntries,
            AtomicInteger nextEntry,
            Context traceContext,
            boolean helper)
            throws IOException {
        var workerSpan = telemetry.startWorker(traceContext, helper);
        Throwable failure = null;
        try (var scope = traceContext.with(workerSpan).makeCurrent()) {
            var validator = configure(engine, options);
            // Same for every entry in this request; resolve once per engine instead of per entry.
            var profiles = resolveProfiles(engine, options);
            while (!(helper && enginePool.hasWaiters())) {
                int index = nextEntry.getAndIncrement();
                if (index >= entries.size()) break;
                responseEntries[index] = validateEntry(validator, entries.get(index), index, profiles, options);
            }
            return validator.reportTimes();
        } catch (IOException | RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            ValidationTelemetry.end(workerSpan, failure);
        }
    }

    /// Validates one entry and builds its response entry (Bundle.entry.response.outcome).
    private Bundle.BundleEntryComponent validateEntry(
            InstanceValidator validator,
            FhirEntryLax entry,
            int index,
            List<StructureDefinition> profiles,
            FhirValidationRequestOptions options) {
        var messages = new ArrayList<ValidationMessage>();
        var bytes = entry.resourceByteArray;
        int size = bytes.length;
        var resourceType = entry.resourceType;
        boolean terminology = !options.disableTerminology;

        long start = System.nanoTime();
        var startInstant = Instant.now();
        var timesBefore = ValidationTelemetry.times(validator);
        var span =
                telemetry.startResource(ValidationTelemetry.OPERATION_VALIDATE_BUNDLE, resourceType, size, terminology);
        telemetry.bundleEntry(span, index, entry.getFullUrl());

        OperationOutcome ooR4;
        boolean isValid = true;
        boolean failed = false;
        try (var scope = span.makeCurrent()) {
            // The bytes are ready for the validator (no narrative, see FhirUtil.splitBundle): nothing
            // is done to the JSON while the engine is held, except by the validator itself.
            validator.validate(null, messages, new ByteArrayInputStream(bytes), FhirFormat.JSON, profiles);
            if (entry.narrativeStripped) {
                dropMissingNarrative(messages);
            }
            ooR4 = messagesToR4Outcome(messages);
            for (var message : messages) {
                if (message.isError()) {
                    isValid = false;
                    break;
                }
            }
        } catch (Exception th) {
            ooR4 = FhirUtil.exceptionToOutcome(th);
            isValid = false;
            failed = true;
        }
        telemetry.endResource(
                span,
                ValidationTelemetry.OPERATION_VALIDATE_BUNDLE,
                resourceType,
                size,
                terminology,
                start,
                startInstant,
                ValidationTelemetry.times(validator).minus(timesBefore),
                failed ? "failed" : isValid ? "valid" : "invalid",
                count(messages, ValidationMessage.IssueSeverity.ERROR)
                        + count(messages, ValidationMessage.IssueSeverity.FATAL),
                count(messages, ValidationMessage.IssueSeverity.WARNING));

        var responseEntry = new Bundle.BundleEntryComponent();
        responseEntry.setFullUrl(entry.getFullUrl());
        responseEntry.setResponse(new Bundle.BundleEntryResponseComponent());
        responseEntry.getResponse().setOutcome(ooR4);
        responseEntry.getResponse().setStatus(isValid ? "200" : "400");
        return responseEntry;
    }

    private static void joinUninterruptibly(Thread thread) {
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public FhirValidationResult validateBytes(
            byte[] resourceBytes, FhirValidatorConfiguration configuration, FhirValidationRequestOptions options)
            throws Exception {
        FhirUtil.PreparedResource resource;
        try {
            resource = FhirUtil.prepareResource(resourceBytes, stripNarrative(configuration));
        } catch (IOException e) {
            // Not JSON: the validator gets it as it is and reports what is wrong with it.
            resource = new FhirUtil.PreparedResource(resourceBytes, null, false);
        }
        return validateResource(resource, configuration, options);
    }

    /// Validates a resource that has been prepared already (see {@link FhirUtil#prepareResource}):
    /// all the work on the JSON of the request is done by then, so none of it happens while an
    /// engine is held.
    public FhirValidationResult validateResource(
            FhirUtil.PreparedResource resource,
            FhirValidatorConfiguration configuration,
            FhirValidationRequestOptions options)
            throws Exception {
        var resourceBytes = resource.bytes();
        var resourceType = resource.resourceType();
        var engine = acquire(ValidationTelemetry.OPERATION_VALIDATE);
        try {
            var validator = configure(engine, options);
            // Before the validation starts: an unknown profile is an error of the request (400), not
            // a failure of the validation.
            var profiles = resolveProfiles(engine, options);

            var validationResult = new FhirValidationResult();
            var parserR4 = new JsonParser();
            parserR4.setOutputStyle(IParser.OutputStyle.NORMAL);

            boolean terminology = !options.disableTerminology;
            long start = System.nanoTime();
            var startInstant = Instant.now();
            var span = telemetry.startResource(
                    ValidationTelemetry.OPERATION_VALIDATE, resourceType, resourceBytes.length, terminology);
            var outcome = "valid";
            var messages = new ArrayList<ValidationMessage>();
            try (var scope = span.makeCurrent()) {
                validator.validate(null, messages, new ByteArrayInputStream(resourceBytes), FhirFormat.JSON, profiles);
                if (resource.narrativeStripped()) {
                    dropMissingNarrative(messages);
                }
                var ooR4 = messagesToR4Outcome(messages);
                validationResult.messages = messages;
                validationResult.resourceBytes = parserR4.composeBytes(ooR4);
                if (messages.stream().anyMatch(ValidationMessage::isError)) {
                    outcome = "invalid";
                }
                log.info(
                        "FhirValidator::validateBytes - OK ({} bytes for {} ms)",
                        resourceBytes.length,
                        (System.nanoTime() - start) / 1_000_000);
            } catch (Exception e) {
                outcome = "failed";
                var stackTrace = ExceptionUtils.getStackTrace(e);
                log.error("FhirValidator::validateBytes - fatal error occurred: {}", String.valueOf(e));
                log.error("  Stack trace: {}", stackTrace);
                var message = new ValidationMessage();
                message.setMessage(e.getMessage());
                message.setType(ValidationMessage.IssueType.EXCEPTION);
                message.setLevel(ValidationMessage.IssueSeverity.FATAL);
                validationResult.resourceBytes = parserR4.composeBytes(FhirUtil.exceptionToOutcome(e));
                validationResult.messages.add(message);
            } finally {
                telemetry.endResource(
                        span,
                        ValidationTelemetry.OPERATION_VALIDATE,
                        resourceType,
                        resourceBytes.length,
                        terminology,
                        start,
                        startInstant,
                        ValidationTelemetry.times(validator),
                        outcome,
                        count(messages, ValidationMessage.IssueSeverity.ERROR)
                                + count(messages, ValidationMessage.IssueSeverity.FATAL),
                        count(messages, ValidationMessage.IssueSeverity.WARNING));
            }
            return validationResult;
        } finally {
            enginePool.release(engine);
        }
    }
}
