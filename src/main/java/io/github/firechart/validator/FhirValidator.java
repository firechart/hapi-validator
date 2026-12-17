package io.github.firechart.validator;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.hl7.fhir.model.utilities.formats.FhirFormat;
import org.hl7.fhir.r4.formats.IParser;
import org.hl7.fhir.r4.formats.JsonParser;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.OperationOutcome;
import org.hl7.fhir.utilities.VersionUtilities;
import org.hl7.fhir.utilities.validation.ValidationMessage;
import org.hl7.fhir.validation.ValidationEngine;
import org.hl7.fhir.validation.instance.InstanceValidator;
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

    public FhirValidator(ValidationEnginePool enginePool) {
        this.enginePool = enginePool;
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
        var sv = configuration.getSv();

        if (VersionUtilities.isR4Ver(sv)) {
            return validateBundleR4Lax(requestBundle, configuration, options);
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
        InstanceValidator validator = engine.getValidator(FhirFormat.JSON);
        if (options.validationLevel != null) {
            validator.getSettings().setLevel(options.validationLevel);
        }
        if (options.disableTerminology) {
            validator.setNoTerminologyChecks(true);
        }
        validator.getSettings().setDisplayWarningMode(true);

        // Language. The validation language (display names in terminology checks) belongs to the
        // validator created above. The locale of the messages belongs to the engine's context,
        // which this request owns until the engine is released, and it is set on every request -
        // never left over from the previous one. The context derives the display language it
        // sends to the terminology server from the same locale.
        var language = options.language != null ? options.language : engine.getLanguage();
        Locale locale;
        if (language != null && !language.isBlank()) {
            validator.setValidationLanguage(language);
            locale = Locale.forLanguageTag(language);
        } else {
            // English unless asked otherwise - not the locale of the machine the service runs on.
            locale = Locale.ENGLISH;
        }
        engine.getContext().setLocale(locale);
        return validator;
    }

    /// Performs "lax" validation of individual entities
    /// within the Bundle. Bundle entries can be invalid (entry.resource can be undefined or
    /// can contain ill-formed elements).
    ///
    /// The number of entries in the request Bundle should be equal to the
    /// number of entries in the response Bundle.
    private FhirValidationResult validateBundleR4Lax(
            byte[] requestBundle, FhirValidatorConfiguration configuration, FhirValidationRequestOptions options)
            throws Exception {

        // Checks
        if (requestBundle == null || requestBundle.length == 0) {
            throw new IllegalArgumentException("Bundle cannot be null");
        }

        var engine = enginePool.acquire();
        try {
            var validator = configure(engine, options);

            var parserR4 = new JsonParser();
            boolean removeText = configuration.removeText != null && configuration.removeText;

            // Result
            var responseBundle = new Bundle();
            responseBundle.setType(Bundle.BundleType.BATCHRESPONSE);

            var entries = FhirUtil.splitBundle(requestBundle);
            // Same for every entry in this request; resolve once instead of per entry.
            var profiles = engine.asSdList(options.profileList);

            // Validates every entry individually
            for (var entry : entries) {
                var messages = new ArrayList<ValidationMessage>();

                OperationOutcome ooR4;
                boolean isValid = true;
                try {
                    // Strip narrative before parsing: HAPI XHTML-parses text.div during the load
                    // phase under ValidationPolicy.EVERYTHING; removing it cuts that cost entirely.
                    var inputBytes = FhirUtil.stripNarrative(entry.resourceByteArray);
                    validator.validate(null, messages, new ByteArrayInputStream(inputBytes), FhirFormat.JSON, profiles);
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
                }

                if (removeText) {
                    ooR4.setText(null);
                }

                // Populate Bundle.entry.response.outcome
                var responseEntry = responseBundle.addEntry();
                responseEntry.setFullUrl(entry.getFullUrl());
                responseEntry.setResponse(new Bundle.BundleEntryResponseComponent());
                responseEntry.getResponse().setOutcome(ooR4);
                if (isValid) {
                    responseEntry.getResponse().setStatus("200");
                } else {
                    responseEntry.getResponse().setStatus("400");
                }
            }

            log.info("FhirValidator::validateBundleR4Lax - {}", validator.reportTimes());

            var result = new FhirValidationResult();
            result.resourceBytes = parserR4.composeBytes(responseBundle);
            return result;
        } finally {
            enginePool.release(engine);
        }
    }

    public FhirValidationResult validateBytes(
            byte[] resourceBytes, FhirValidatorConfiguration configuration, FhirValidationRequestOptions options)
            throws Exception {
        long start = System.currentTimeMillis();

        var engine = enginePool.acquire();
        try {
            var validator = configure(engine, options);

            var validationResult = new FhirValidationResult();
            var parserR4 = new JsonParser();
            parserR4.setOutputStyle(IParser.OutputStyle.NORMAL);
            try {
                var messages = new ArrayList<ValidationMessage>();

                var inputBytes = FhirUtil.stripNarrative(resourceBytes);
                validator.validate(
                        null,
                        messages,
                        new ByteArrayInputStream(inputBytes),
                        FhirFormat.JSON,
                        engine.asSdList(options.profileList));
                boolean removeText = configuration.getRemoveText() != null && configuration.getRemoveText();
                var ooR4 = messagesToR4Outcome(messages);
                if (removeText) {
                    ooR4.setText(null);
                }
                validationResult.messages = messages;
                validationResult.resourceBytes = parserR4.composeBytes(ooR4);
                long timeElapsed = System.currentTimeMillis() - start;
                log.info("FhirValidator::validateBytes - OK ({} bytes for {} ms)", resourceBytes.length, timeElapsed);
            } catch (Exception e) {
                var stackTrace = ExceptionUtils.getStackTrace(e);
                log.error("FhirValidator::validateBytes - fatal error occurred: {}", String.valueOf(e));
                log.error("  Stack trace: {}", stackTrace);
                var message = new ValidationMessage();
                message.setMessage(e.getMessage());
                message.setType(ValidationMessage.IssueType.EXCEPTION);
                message.setLevel(ValidationMessage.IssueSeverity.FATAL);
                validationResult.resourceBytes = parserR4.composeBytes(FhirUtil.exceptionToOutcome(e));
                validationResult.messages.add(message);
            }
            return validationResult;
        } finally {
            enginePool.release(engine);
        }
    }
}
