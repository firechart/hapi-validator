package io.github.firechart.validator;

import java.util.List;
import java.util.Optional;
import org.hl7.fhir.r4.model.Enumerations;
import org.hl7.fhir.r4.model.OperationDefinition;
import org.hl7.fhir.r4.model.OperationDefinition.OperationParameterUse;

/// The FHIR operations this service exposes, described as {@code OperationDefinition} resources.
///
/// The service deliberately does not claim to implement the HL7-defined
/// {@code http://hl7.org/fhir/OperationDefinition/Resource-validate}: it also works at the system
/// level, takes extra parameters ({@code tx}, {@code level}) and has no resource store. Instead it
/// publishes its own definitions under {@link #CANONICAL_BASE}; the CapabilityStatement at
/// {@code /metadata} refers to them, and they are served at {@code /OperationDefinition/{id}}.
public final class FhirOperations {

    /// Base of the canonical URLs of the definitions below. Canonical URLs identify the
    /// definitions independently of where a particular instance of the service is deployed.
    public static final String CANONICAL_BASE = "https://firechart.github.io/hapi-validator";

    public static final String VALIDATE_ID = "validate";
    public static final String VALIDATE_BUNDLE_ID = "validate-bundle";

    public static final String VALIDATE_URL = CANONICAL_BASE + "/OperationDefinition/" + VALIDATE_ID;
    public static final String VALIDATE_BUNDLE_URL = CANONICAL_BASE + "/OperationDefinition/" + VALIDATE_BUNDLE_ID;

    private static final String HL7_VALIDATE_URL = "http://hl7.org/fhir/OperationDefinition/Resource-validate";

    private FhirOperations() {}

    /// Returns the definition with the given logical id, if this service defines one.
    public static Optional<OperationDefinition> byId(String id) {
        return switch (id) {
            case VALIDATE_ID -> Optional.of(validate());
            case VALIDATE_BUNDLE_ID -> Optional.of(validateBundle());
            default -> Optional.empty();
        };
    }

    public static List<OperationDefinition> all() {
        return List.of(validate(), validateBundle());
    }

    /// `$validate` at the system, type and instance level.
    public static OperationDefinition validate() {
        var od = base(VALIDATE_ID, VALIDATE_URL, "Validate", "Validate a resource");
        od.setCode("validate");
        od.setDescription("Validates a resource against the base FHIR specification, the loaded implementation "
                + "guides and, optionally, a given profile. Compatible with the standard $validate operation ("
                + HL7_VALIDATE_URL + ") when invoked at the type or instance level, with these differences: "
                + "it can also be invoked at the system level, in which case the resource type is taken from "
                + "the resource itself; it accepts the additional 'tx', 'level', 'language' and 'strip-narrative' parameters; and, since the "
                + "service does not store resources, the resource to validate must always be supplied.");
        od.setComment("Invocation: POST [base]/$validate, [base]/[type]/$validate or [base]/[type]/[id]/$validate. "
                + "The body is either the resource itself or a Parameters resource. Input parameters may also be "
                + "passed in the query string (except 'resource'); query string values take precedence. At the type "
                + "and instance level the request is rejected if the resource type does not match the URL. The "
                + "response is always 200 with an OperationOutcome, whether the resource is valid or not; 4xx/5xx "
                + "(also with an OperationOutcome) mean the request itself could not be processed.");
        od.addResource("Resource");
        od.setSystem(true).setType(true).setInstance(true);

        od.addParameter()
                .setName("resource")
                .setUse(OperationParameterUse.IN)
                .setMin(1)
                .setMax("1")
                .setType("Resource")
                .setDocumentation("The resource to validate. Required: the service does not store resources, so it "
                        + "cannot validate a resource by id alone.");
        od.addParameter()
                .setName("mode")
                .setUse(OperationParameterUse.IN)
                .setMin(0)
                .setMax("1")
                .setType("code")
                .setDocumentation("Accepted for compatibility with the standard operation and ignored: without a "
                        + "resource store there is no create/update/delete context to check against.")
                .getBinding()
                .setStrength(Enumerations.BindingStrength.REQUIRED)
                .setValueSet("http://hl7.org/fhir/ValueSet/resource-validation-mode|4.0.1");
        od.addParameter()
                .setName("profile")
                .setUse(OperationParameterUse.IN)
                .setMin(0)
                .setMax("1")
                .setType("uri")
                .setDocumentation("A profile to validate against, in addition to the profiles the resource claims in "
                        + "meta.profile. Must be available in one of the loaded implementation guides.");
        addCommonParameters(od);
        od.addParameter()
                .setName("return")
                .setUse(OperationParameterUse.OUT)
                .setMin(1)
                .setMax("1")
                .setType("OperationOutcome")
                .setDocumentation("The validation result. If there are no issues, it contains a single "
                        + "informational issue saying so.");
        return od;
    }

    /// `$validate-bundle` at the system level.
    public static OperationDefinition validateBundle() {
        var od = base(VALIDATE_BUNDLE_ID, VALIDATE_BUNDLE_URL, "ValidateBundle", "Validate the entries of a Bundle");
        od.setCode("validate-bundle");
        od.setDescription("Validates every entry of a Bundle individually, as if each resource were sent to "
                + "$validate on its own, and returns a batch-response Bundle with one entry per request entry, "
                + "in the same order and with the same fullUrl. Each response entry carries the OperationOutcome "
                + "of its resource and the status 200 (no errors) or 400 (errors).");
        od.setComment("Invocation: POST [base]/$validate-bundle. The body is either the Bundle itself or a "
                + "Parameters resource. Entries without a resource or with an unparseable resource still get a "
                + "response entry. References between entries are not resolved.");
        od.setSystem(true).setType(false).setInstance(false);

        od.addParameter()
                .setName("resource")
                .setUse(OperationParameterUse.IN)
                .setMin(1)
                .setMax("1")
                .setType("Bundle")
                .setDocumentation("The Bundle whose entries are validated. Any Bundle type is accepted.");
        addCommonParameters(od);
        od.addParameter()
                .setName("return")
                .setUse(OperationParameterUse.OUT)
                .setMin(1)
                .setMax("1")
                .setType("Bundle")
                .setDocumentation("A batch-response Bundle with an OperationOutcome per entry.");
        return od;
    }

    private static OperationDefinition base(String id, String url, String name, String title) {
        var od = new OperationDefinition();
        od.setId(id);
        od.setUrl(url);
        od.setVersion(ApplicationProperties.getAppVersion());
        od.setName(name);
        od.setTitle(title);
        od.setStatus(Enumerations.PublicationStatus.ACTIVE);
        od.setKind(OperationDefinition.OperationKind.OPERATION);
        od.setAffectsState(false);
        return od;
    }

    private static void addCommonParameters(OperationDefinition od) {
        od.addParameter()
                .setName("tx")
                .setUse(OperationParameterUse.IN)
                .setMin(0)
                .setMax("1")
                .setType("boolean")
                .setDocumentation(
                        "Set to false to skip terminology (code) validation for this request. Default: "
                                + "true. Without a terminology server the codes are checked against the code systems "
                                + "and value sets of the loaded packages only. In the query string, 'false' and '0' are accepted.");
        od.addParameter()
                .setName("level")
                .setUse(OperationParameterUse.IN)
                .setMin(0)
                .setMax("1")
                .setType("code")
                .setDocumentation("The minimum severity of the issues to report: 'info' (all issues), 'warning' "
                        + "(warnings and errors) or 'error' (errors only); 'warnings' and 'errors' are accepted as "
                        + "well. Default, and for any other value: all issues.");
        od.addParameter()
                .setName("language")
                .setUse(OperationParameterUse.IN)
                .setMin(0)
                .setMax("1")
                .setType("code")
                .setDocumentation("A BCP 47 language tag, e.g. 'de' or 'de-DE'. Sets the language of the validation "
                        + "messages (English is used where a message has no translation) and the language in "
                        + "which the display names of codes are checked. Default: the language configured for "
                        + "the service.");
        od.addParameter()
                .setName("strip-narrative")
                .setUse(OperationParameterUse.IN)
                .setMin(0)
                .setMax("1")
                .setType("boolean")
                .setDocumentation("Whether the narrative (the top-level 'text' element) is left out of the "
                        + "validation. With true the XHTML of the narrative is not checked, which saves time, and "
                        + "the best practice warning that a resource has no narrative (dom-6) is not reported for a "
                        + "resource that has one. With false the narrative is validated like the rest of the "
                        + "resource. Narratives of contained resources and of Composition sections are always "
                        + "validated. Default: the value configured for the service. In the query string, "
                        + "'true', 'false', '1' and '0' are accepted.");
    }
}
