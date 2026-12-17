package io.github.firechart.validator;

import io.swagger.v3.oas.annotations.Hidden;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.servers.Server;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Date;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.r4.formats.JsonParser;
import org.hl7.fhir.r4.model.CapabilityStatement;
import org.hl7.fhir.r4.model.Enumerations;
import org.hl7.fhir.r4.model.ResourceType;
import org.hl7.fhir.validation.service.utils.ValidationLevel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@OpenAPIDefinition(
        servers = {@Server(url = "/", description = "Default Server URL")},
        info = @Info(title = "FHIR REST API validator"))
@RestController
@Slf4j
@CrossOrigin(
        origins = "*",
        allowedHeaders = "*",
        methods = {
            RequestMethod.DELETE,
            RequestMethod.GET,
            RequestMethod.HEAD,
            RequestMethod.POST,
            RequestMethod.OPTIONS,
            RequestMethod.PATCH,
            RequestMethod.PUT
        })
public class FhirValidationController {
    /**
     * Maximum accepted request body size (100 MiB) to guard against memory exhaustion.
     */
    private static final long MAX_REQUEST_BYTES = 100L * 1024 * 1024;

    @Autowired
    FhirValidatorConfiguration configuration;

    @Autowired
    FhirValidator validator;

    @Autowired
    ValidationEnginePool enginePool;

    FhirValidationController() {
        log.info("FhirValidationController constructor called");
    }

    /**
     * Reads the request body fully, but rejects payloads larger than {@link #MAX_REQUEST_BYTES}.
     */
    private static byte[] readLimited(HttpServletRequest request) throws java.io.IOException {
        var bytes = request.getInputStream().readNBytes((int) Math.min(MAX_REQUEST_BYTES + 1, Integer.MAX_VALUE));
        if (bytes.length > MAX_REQUEST_BYTES) {
            throw new IllegalArgumentException(
                    "Request body exceeds maximum allowed size of " + MAX_REQUEST_BYTES + " bytes");
        }
        return bytes;
    }

    @Hidden
    @GetMapping(
            value = "/",
            produces = {MediaType.TEXT_HTML_VALUE})
    public String index() {
        // Read values from the shared configuration into locals; never mutate the
        // shared singleton from a request handler.
        var txServer = configuration.txServer == null ? "" : configuration.txServer;

        var fhirVersion = configuration.sv;
        if (fhirVersion == null) fhirVersion = "4.0.1";

        var appVersion = ApplicationProperties.getAppVersion();

        String result = "<html><head><title>FHIR VALIDATOR REST API</title>"
                + "<link rel='stylesheet' href='https://cdn.jsdelivr.net/npm/bootstrap@5.0.2/dist/css/bootstrap.min.css'>"
                + "</head>"
                + "<body><div class='container'><h1 class='h1'>FHIR REST API validator</h1>"
                + "<h3>"
                + appVersion + "</h3>" + "<div class='mt-2 mb-2'><strong>Configuration</strong></div>"
                + "<table class='table'>"
                + "<tr><td>FHIR version</td><td>"
                + fhirVersion + "</td></tr>" + "<tr><td>Used implementation guides</td><td>"
                + String.join("<br />", configuration.ig) + "</td></tr>" + "<tr><td>Terminology server URL</td><td>"
                + txServer + "</td></tr>" + "</table>"
                + "<div class='mt-2 mb-2'>"
                + "   <a href='/swagger-ui/index.html'>Swagger / OpenAPI</a>"
                + " &middot; <a href='/metadata'>CapabilityStatement</a>"
                + " &middot; <a href='/actuator/info'>Info</a>"
                + " &middot; <a href='/actuator/health'>Health</a>"
                + "</div></body></html>";
        return result;
    }

    /// Shared implementation of `$validate` at all levels (see {@link FhirOperations#validate()}).
    /// Parses the body (bare resource, or a {@code Parameters} resource), optionally checks the
    /// resource's own {@code resourceType} against {@code expectedResourceType}, runs validation,
    /// and returns the result as a FHIR {@code OperationOutcome}. Request errors are thrown as
    /// {@link IllegalArgumentException} and reported by {@link FhirExceptionHandler}.
    ///
    /// @param expectedResourceType the {resourceType} path segment for the type-/instance-level
    ///                              routes, or {@code null} for the system-level route (no type check).
    private ResponseEntity<byte[]> handleValidate(
            HttpServletRequest request,
            String expectedResourceType,
            String queryProfile,
            String tx,
            String level,
            String language,
            String stripNarrative)
            throws Exception {
        log.debug("FhirValidationController::handleValidate called (resourceType={})", expectedResourceType);

        // Admission comes first: an overloaded service must reject the request before it reads the
        // body (up to MAX_REQUEST_BYTES) into memory.
        try (var admission = enginePool.admit()) {
            return validateAdmitted(request, expectedResourceType, queryProfile, tx, level, language, stripNarrative);
        }
    }

    private ResponseEntity<byte[]> validateAdmitted(
            HttpServletRequest request,
            String expectedResourceType,
            String queryProfile,
            String tx,
            String level,
            String language,
            String stripNarrative)
            throws Exception {
        var bytes = readLimited(request);
        var parsed = FhirUtil.parseValidateRequestBody(
                bytes, flag("strip-narrative", stripNarrative), FhirValidator.stripNarrative(configuration));

        if (parsed.resourceBytes == null) {
            // Only reachable when the body was a Parameters resource with no 'resource' part.
            throw new IllegalArgumentException("The request body did not contain a 'resource' parameter to validate. "
                    + "This service does not persist resources, so validating a stored "
                    + "resource by id alone (with no body) is not supported.");
        }

        if (expectedResourceType != null) {
            var actualResourceType = parsed.resourceType;
            if (actualResourceType != null && !expectedResourceType.equals(actualResourceType)) {
                throw new IllegalArgumentException("Resource type mismatch: the URL specifies '" + expectedResourceType
                        + "' but the submitted resource has resourceType '" + actualResourceType + "'.");
            }
        }

        if (parsed.mode != null) {
            log.debug(
                    "FhirValidationController::handleValidate - mode='{}' (accepted, not enforced: "
                            + "this service has no resource store to check create/update/delete semantics against)",
                    parsed.mode);
        }

        var options = requestOptions(tx, parsed.tx, level, parsed.level, language, parsed.language);
        // profile is 0..1; the query parameter takes precedence over a Parameters-body profile part.
        var profile = (queryProfile != null && !queryProfile.isBlank()) ? queryProfile : parsed.profile;
        if (profile != null && !profile.isBlank()) {
            options.profileList.add(profile);
        }
        options.mode = parsed.mode;

        var resource =
                new FhirUtil.PreparedResource(parsed.resourceBytes, parsed.resourceType, parsed.narrativeStripped);
        var result = validator.validateResource(resource, configuration, options);
        return ResponseEntity.ok().contentType(FhirExceptionHandler.FHIR_JSON).body(result.resourceBytes);
    }

    /// Reads a boolean operation parameter from the query string: {@code true}/{@code 1} or
    /// {@code false}/{@code 0}, {@code null} if it is absent.
    ///
    /// @throws IllegalArgumentException for any other value
    private static Boolean flag(String name, String value) {
        if (value == null || value.isBlank()) return null;
        return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "true", "1" -> Boolean.TRUE;
            case "false", "0" -> Boolean.FALSE;
            default ->
                throw new IllegalArgumentException(
                        "Invalid '" + name + "' parameter: '" + value + "' is not 'true' or 'false'.");
        };
    }

    /// Combines the {@code tx}, {@code level} and {@code language} operation parameters from the
    /// query string and from a {@code Parameters} body; query string values take precedence.
    private FhirValidationRequestOptions requestOptions(
            String queryTx,
            Boolean bodyTx,
            String queryLevel,
            String bodyLevel,
            String queryLanguage,
            String bodyLanguage) {
        var options = new FhirValidationRequestOptions();
        if (configuration.txServer == null || configuration.txServer.isEmpty()) {
            // No terminology server configured: terminology validation is always off.
            options.disableTerminology = true;
        } else if (queryTx != null && !queryTx.isBlank()) {
            // tx=false or tx=0 (case-insensitive) disables terminology validation.
            options.disableTerminology = "false".equalsIgnoreCase(queryTx) || "0".equals(queryTx);
        } else {
            options.disableTerminology = Boolean.FALSE.equals(bodyTx);
        }
        var level = (queryLevel != null && !queryLevel.isBlank()) ? queryLevel : bodyLevel;
        options.validationLevel = ValidationLevel.fromCode(level);
        var language = (queryLanguage != null && !queryLanguage.isBlank()) ? queryLanguage : bodyLanguage;
        if (language != null && !language.isBlank()) {
            options.language = FhirUtil.checkLanguageTag(language.trim());
        }
        return options;
    }

    @Operation(
            summary = "Validates a FHIR resource of any type ($validate, system level)",
            description =
                    "The $validate operation of this service (" + FhirOperations.VALIDATE_URL + ") "
                            + "invoked at the system level: the resource type is taken from the resource itself. Unlike "
                            + "the standard $validate, which is defined only at the type and instance level, it needs no "
                            + "resource type in the URL. The body is either the resource itself or a Parameters resource "
                            + "with 'resource' (required), 'mode', 'profile', 'tx', 'level', 'language' and 'strip-narrative' parameters.",
            requestBody =
                    @RequestBody(
                            description =
                                    "A FHIR resource to validate, or a Parameters resource wrapping resource/mode/profile, in JSON format",
                            content = @Content(mediaType = "application/fhir+json", schema = @Schema(type = "object")),
                            required = true),
            responses = {
                @ApiResponse(
                        responseCode = "200",
                        description = "Success",
                        content = @Content(mediaType = "application/json", schema = @Schema(type = "object"))),
                @ApiResponse(
                        responseCode = "400",
                        description = "Bad Request",
                        content =
                                @Content(
                                        mediaType = "application/fhir+json",
                                        schema = @Schema(type = "object", description = "OperationOutcome"))),
                @ApiResponse(
                        responseCode = "500",
                        description = "Internal Server Error",
                        content =
                                @Content(
                                        mediaType = "application/fhir+json",
                                        schema = @Schema(type = "object", description = "OperationOutcome")))
            })
    @Parameter(
            in = ParameterIn.QUERY,
            name = "profile",
            required = false,
            schema = @Schema(type = "string"),
            description = "Optional. A single FHIR profile URL to validate against.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "tx",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "Optional. Disables codes validation for individual requests. Acceptable values are 'false' and '0'.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "level",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "The minimum level to report issues - e.g. ignore hints and warnings. By default, all issues are returned. Acceptable values: info|warning|warnings|error|errors")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "language",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "Optional. Language tag (e.g. 'de', 'de-DE') of the validation messages and of the display names checked in terminology validation. Default: the configured language.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "strip-narrative",
            required = false,
            schema = @Schema(type = "boolean"),
            description =
                    "Optional. Whether the narrative (the top-level 'text') is left out of the validation: 'true' (faster, the XHTML is not checked) or 'false' (the narrative is validated). Default: the configured value.")
    @PostMapping(
            value = "/$validate",
            consumes = {"application/json", "text/json", "application/fhir+json"},
            produces = {"application/json", "text/json", "application/fhir+json"})
    public ResponseEntity<byte[]> validateRequest(
            HttpServletRequest request,
            @RequestParam(value = "profile", required = false) String profile,
            @RequestParam(value = "tx", required = false) String tx,
            @RequestParam(value = "level", required = false) String level,
            @RequestParam(value = "language", required = false) String language,
            @RequestParam(value = "strip-narrative", required = false) String stripNarrative)
            throws Exception {
        return handleValidate(request, null, profile, tx, level, language, stripNarrative);
    }

    @Operation(
            summary = "Validates a FHIR resource (non-standard, for Blaze external-validator compatibility)",
            description = "Not part of the FHIR spec. Matches the 'external validator' contract used by the "
                    + "Blaze FHIR server (https://blaze-server.org/validation/external-validator.html): "
                    + "POST <EXTERN_VALIDATOR_URL>/validateResource with the resource as the body, returning an "
                    + "OperationOutcome. Blaze configures the base URL via its EXTERN_VALIDATOR_URL setting and "
                    + "always appends '/validateResource' itself - point that setting at this server's base URL "
                    + "to use it as Blaze's external validator. Functionally identical to /$validate above (same "
                    + "handling, including Parameters-wrapped bodies and the query parameters below); exists "
                    + "only under this separate path for Blaze to find it.",
            requestBody =
                    @RequestBody(
                            description =
                                    "A FHIR resource to validate, or a Parameters resource wrapping resource/mode/profile, in JSON format",
                            content = @Content(mediaType = "application/fhir+json", schema = @Schema(type = "object")),
                            required = true),
            responses = {
                @ApiResponse(
                        responseCode = "200",
                        description = "Success",
                        content = @Content(mediaType = "application/json", schema = @Schema(type = "object"))),
                @ApiResponse(
                        responseCode = "400",
                        description = "Bad Request",
                        content =
                                @Content(
                                        mediaType = "application/fhir+json",
                                        schema = @Schema(type = "object", description = "OperationOutcome"))),
                @ApiResponse(
                        responseCode = "500",
                        description = "Internal Server Error",
                        content =
                                @Content(
                                        mediaType = "application/fhir+json",
                                        schema = @Schema(type = "object", description = "OperationOutcome")))
            })
    @Parameter(
            in = ParameterIn.QUERY,
            name = "profile",
            required = false,
            schema = @Schema(type = "string"),
            description = "Optional. A single FHIR profile URL to validate against.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "tx",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "Optional. Disables codes validation for individual requests. Acceptable values are 'false' and '0'.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "level",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "The minimum level to report issues - e.g. ignore hints and warnings. By default, all issues are returned. Acceptable values: info|warning|warnings|error|errors")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "language",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "Optional. Language tag (e.g. 'de', 'de-DE') of the validation messages and of the display names checked in terminology validation. Default: the configured language.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "strip-narrative",
            required = false,
            schema = @Schema(type = "boolean"),
            description =
                    "Optional. Whether the narrative (the top-level 'text') is left out of the validation: 'true' (faster, the XHTML is not checked) or 'false' (the narrative is validated). Default: the configured value.")
    @PostMapping(
            value = "/validateResource",
            consumes = {"application/json", "text/json", "application/fhir+json"},
            produces = {"application/json", "text/json", "application/fhir+json"})
    public ResponseEntity<byte[]> validateResource(
            HttpServletRequest request,
            @RequestParam(value = "profile", required = false) String profile,
            @RequestParam(value = "tx", required = false) String tx,
            @RequestParam(value = "level", required = false) String level,
            @RequestParam(value = "language", required = false) String language,
            @RequestParam(value = "strip-narrative", required = false) String stripNarrative)
            throws Exception {
        return handleValidate(request, null, profile, tx, level, language, stripNarrative);
    }

    @Operation(
            summary = "Validates a FHIR resource of the given type ($validate, type level)",
            description = "The $validate operation of this service (" + FhirOperations.VALIDATE_URL + ") "
                    + "invoked at the type level, compatible with the standard $validate "
                    + "(https://hl7.org/fhir/R4/resource-operation-validate.html). The body is either the resource "
                    + "itself or a Parameters resource with 'resource' (required), 'mode', 'profile', 'tx' and "
                    + "'level' parameters. If the resource's own resourceType does not match {resourceType} in "
                    + "the URL, a 400 error is returned.",
            requestBody =
                    @RequestBody(
                            description =
                                    "A FHIR resource to validate, or a Parameters resource wrapping resource/mode/profile, in JSON format",
                            content = @Content(mediaType = "application/fhir+json", schema = @Schema(type = "object")),
                            required = true),
            responses = {
                @ApiResponse(
                        responseCode = "200",
                        description = "Success",
                        content = @Content(mediaType = "application/json", schema = @Schema(type = "object"))),
                @ApiResponse(
                        responseCode = "400",
                        description = "Bad Request",
                        content =
                                @Content(
                                        mediaType = "application/fhir+json",
                                        schema = @Schema(type = "object", description = "OperationOutcome"))),
                @ApiResponse(
                        responseCode = "500",
                        description = "Internal Server Error",
                        content =
                                @Content(
                                        mediaType = "application/fhir+json",
                                        schema = @Schema(type = "object", description = "OperationOutcome")))
            })
    @Parameter(
            in = ParameterIn.PATH,
            name = "resourceType",
            required = true,
            schema = @Schema(type = "string"),
            description = "The FHIR resource type the submitted resource must conform to, e.g. 'Patient'.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "profile",
            required = false,
            schema = @Schema(type = "string"),
            description = "Optional. A single FHIR profile URL to validate against.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "tx",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "Optional. Disables codes validation for individual requests. Acceptable values are 'false' and '0'.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "level",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "The minimum level to report issues - e.g. ignore hints and warnings. By default, all issues are returned. Acceptable values: info|warning|warnings|error|errors")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "language",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "Optional. Language tag (e.g. 'de', 'de-DE') of the validation messages and of the display names checked in terminology validation. Default: the configured language.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "strip-narrative",
            required = false,
            schema = @Schema(type = "boolean"),
            description =
                    "Optional. Whether the narrative (the top-level 'text') is left out of the validation: 'true' (faster, the XHTML is not checked) or 'false' (the narrative is validated). Default: the configured value.")
    @PostMapping(
            value = "/{resourceType}/$validate",
            consumes = {"application/json", "text/json", "application/fhir+json"},
            produces = {"application/json", "text/json", "application/fhir+json"})
    public ResponseEntity<byte[]> validateTypeLevel(
            HttpServletRequest request,
            @PathVariable("resourceType") String resourceType,
            @RequestParam(value = "profile", required = false) String profile,
            @RequestParam(value = "tx", required = false) String tx,
            @RequestParam(value = "level", required = false) String level,
            @RequestParam(value = "language", required = false) String language,
            @RequestParam(value = "strip-narrative", required = false) String stripNarrative)
            throws Exception {
        return handleValidate(request, resourceType, profile, tx, level, language, stripNarrative);
    }

    @Operation(
            summary =
                    "Validates a FHIR resource against its declared type and id (standard $validate operation, instance level)",
            description = "The $validate operation of this service (" + FhirOperations.VALIDATE_URL + ") "
                    + "invoked at the instance level, compatible with the standard $validate "
                    + "(https://hl7.org/fhir/R4/resource-operation-validate.html) for the 'validate this "
                    + "body as if it were the new content of resource {resourceType}/{id}' case. This "
                    + "service does not persist resources, so the no-body form defined by the spec "
                    + "('validate the resource currently stored under this id') is not supported and "
                    + "returns 400 - a body is always required here.",
            requestBody =
                    @RequestBody(
                            description =
                                    "A FHIR resource to validate, or a Parameters resource wrapping resource/mode/profile, in JSON format",
                            content = @Content(mediaType = "application/fhir+json", schema = @Schema(type = "object")),
                            required = true),
            responses = {
                @ApiResponse(
                        responseCode = "200",
                        description = "Success",
                        content = @Content(mediaType = "application/json", schema = @Schema(type = "object"))),
                @ApiResponse(
                        responseCode = "400",
                        description = "Bad Request",
                        content =
                                @Content(
                                        mediaType = "application/fhir+json",
                                        schema = @Schema(type = "object", description = "OperationOutcome"))),
                @ApiResponse(
                        responseCode = "500",
                        description = "Internal Server Error",
                        content =
                                @Content(
                                        mediaType = "application/fhir+json",
                                        schema = @Schema(type = "object", description = "OperationOutcome")))
            })
    @Parameter(
            in = ParameterIn.PATH,
            name = "resourceType",
            required = true,
            schema = @Schema(type = "string"),
            description = "The FHIR resource type the submitted resource must conform to, e.g. 'Patient'.")
    @Parameter(
            in = ParameterIn.PATH,
            name = "id",
            required = true,
            schema = @Schema(type = "string"),
            description =
                    "The logical id the submitted resource is being validated against (not looked up; this service has no resource store).")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "profile",
            required = false,
            schema = @Schema(type = "string"),
            description = "Optional. A single FHIR profile URL to validate against.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "tx",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "Optional. Disables codes validation for individual requests. Acceptable values are 'false' and '0'.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "level",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "The minimum level to report issues - e.g. ignore hints and warnings. By default, all issues are returned. Acceptable values: info|warning|warnings|error|errors")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "language",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "Optional. Language tag (e.g. 'de', 'de-DE') of the validation messages and of the display names checked in terminology validation. Default: the configured language.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "strip-narrative",
            required = false,
            schema = @Schema(type = "boolean"),
            description =
                    "Optional. Whether the narrative (the top-level 'text') is left out of the validation: 'true' (faster, the XHTML is not checked) or 'false' (the narrative is validated). Default: the configured value.")
    @PostMapping(
            value = "/{resourceType}/{id}/$validate",
            consumes = {"application/json", "text/json", "application/fhir+json"},
            produces = {"application/json", "text/json", "application/fhir+json"})
    public ResponseEntity<byte[]> validateInstanceLevel(
            HttpServletRequest request,
            @PathVariable("resourceType") String resourceType,
            @PathVariable("id") String id,
            @RequestParam(value = "profile", required = false) String profile,
            @RequestParam(value = "tx", required = false) String tx,
            @RequestParam(value = "level", required = false) String level,
            @RequestParam(value = "language", required = false) String language,
            @RequestParam(value = "strip-narrative", required = false) String stripNarrative)
            throws Exception {
        log.debug("FhirValidationController::validateInstanceLevel called for {}/{}", resourceType, id);
        return handleValidate(request, resourceType, profile, tx, level, language, stripNarrative);
    }

    @Operation(
            summary = "Validates every entry of a Bundle ($validate-bundle, system level)",
            description = "The $validate-bundle operation of this service (" + FhirOperations.VALIDATE_BUNDLE_URL
                    + "). Validates each entry individually and returns a batch-response Bundle with an "
                    + "OperationOutcome per entry, in the same order. The body is either the Bundle itself or a "
                    + "Parameters resource with 'resource' (required), 'tx' and 'level' parameters.",
            requestBody =
                    @RequestBody(
                            description = "A FHIR bundle to validate, in JSON format",
                            content = @Content(mediaType = "application/fhir+json", schema = @Schema(type = "object")),
                            required = true),
            responses = {
                @ApiResponse(
                        responseCode = "200",
                        description = "Success. Returned value is a FHIR Bundle of type batch-response.",
                        content = @Content(mediaType = "application/json", schema = @Schema(type = "object"))),
                @ApiResponse(
                        responseCode = "400",
                        description = "Bad Request",
                        content =
                                @Content(
                                        mediaType = "application/fhir+json",
                                        schema = @Schema(type = "object", description = "OperationOutcome"))),
                @ApiResponse(
                        responseCode = "500",
                        description = "Internal Server Error",
                        content =
                                @Content(
                                        mediaType = "application/fhir+json",
                                        schema = @Schema(type = "object", description = "OperationOutcome")))
            })
    @Parameter(
            in = ParameterIn.QUERY,
            name = "tx",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "Optional. Disables codes validation for individual requests. Acceptable values are 'false' and '0'.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "level",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "The minimum level to report issues - e.g. ignore hints and warnings. By default, all issues are returned.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "language",
            required = false,
            schema = @Schema(type = "string"),
            description =
                    "Optional. Language tag (e.g. 'de', 'de-DE') of the validation messages and of the display names checked in terminology validation. Default: the configured language.")
    @Parameter(
            in = ParameterIn.QUERY,
            name = "strip-narrative",
            required = false,
            schema = @Schema(type = "boolean"),
            description =
                    "Optional. Whether the narrative (the top-level 'text') is left out of the validation: 'true' (faster, the XHTML is not checked) or 'false' (the narrative is validated). Default: the configured value.")
    @PostMapping(
            value = "/$validate-bundle",
            consumes = {"application/json", "text/json", "application/fhir+json"},
            produces = {"application/json", "text/json", "application/fhir+json"})
    public ResponseEntity<byte[]> validateBundle(
            HttpServletRequest request,
            @RequestParam(value = "tx", required = false) String tx,
            @RequestParam(value = "level", required = false) String level,
            @RequestParam(value = "language", required = false) String language,
            @RequestParam(value = "strip-narrative", required = false) String stripNarrative)
            throws Exception {
        log.debug("FhirValidationController::validateBundle called");
        try (var admission = enginePool.admit()) {
            var body = readLimited(request);
            var parsed = FhirUtil.parseValidateBundleRequestBody(
                    body, flag("strip-narrative", stripNarrative), FhirValidator.stripNarrative(configuration));
            if (parsed.entries == null) {
                throw new IllegalArgumentException(
                        "The request body did not contain a 'resource' parameter with the Bundle to validate.");
            }
            var options = requestOptions(tx, parsed.tx, level, parsed.level, language, parsed.language);
            var result = validator.validateBundle(parsed.entries, body.length, configuration, options);
            return ResponseEntity.ok()
                    .contentType(FhirExceptionHandler.FHIR_JSON)
                    .body(result.resourceBytes);
        }
    }

    @Operation(
            summary = "FHIR CapabilityStatement describing the operations this server supports",
            description = "Declares the $validate operation at the system level and for every resource type, and "
                    + "the $validate-bundle operation at the system level. Both refer to this service's own "
                    + "OperationDefinitions (see /OperationDefinition/{id}). implementationGuide lists the "
                    + "canonical URLs of the configured implementation guides, whose profiles are available "
                    + "for validation.")
    @GetMapping(
            value = "/metadata",
            produces = {"application/json", "application/fhir+json"})
    public ResponseEntity<byte[]> metadata() throws java.io.IOException {
        var cs = new CapabilityStatement();
        cs.setStatus(Enumerations.PublicationStatus.ACTIVE);
        cs.setDate(new Date());
        cs.setKind(CapabilityStatement.CapabilityStatementKind.INSTANCE);
        cs.getSoftware().setName("FHIR REST API validator").setVersion(ApplicationProperties.getAppVersion());
        cs.getImplementation().setDescription("FHIR validation service. Resources are validated, not stored.");
        try {
            cs.setFhirVersion(Enumerations.FHIRVersion.fromCode(configuration.getSv()));
        } catch (Exception ex) {
            cs.setFhirVersion(Enumerations.FHIRVersion._4_0_1);
        }
        cs.addFormat("json");
        // The configured guides only, not their dependencies: the server supports these in full.
        var loadedGuides = enginePool.implementationGuides();
        for (var ig : configuration.getIg()) {
            var packageId = ig.contains("#") ? ig.substring(0, ig.indexOf('#')) : ig;
            var canonical = loadedGuides.get(packageId);
            if (canonical != null) {
                cs.addImplementationGuide(canonical);
            } else {
                log.warn("No ImplementationGuide resource found for configured package {}", ig);
            }
        }

        var rest = cs.addRest();
        rest.setMode(CapabilityStatement.RestfulCapabilityMode.SERVER);
        rest.setDocumentation("Validation only: no resources are stored, so no interactions other than the "
                + "operations below are supported.");
        rest.addOperation().setName("validate").setDefinition(FhirOperations.VALIDATE_URL);
        rest.addOperation().setName("validate-bundle").setDefinition(FhirOperations.VALIDATE_BUNDLE_URL);
        for (var type : ResourceType.values()) {
            rest.addResource()
                    .setType(type.name())
                    .addOperation()
                    .setName("validate")
                    .setDefinition(FhirOperations.VALIDATE_URL);
        }

        return ResponseEntity.ok().contentType(FhirExceptionHandler.FHIR_JSON).body(new JsonParser().composeBytes(cs));
    }

    @Operation(
            summary = "The OperationDefinitions of the operations this server supports",
            description = "Returns the definition of an operation declared in /metadata: 'validate' or "
                    + "'validate-bundle'.")
    @GetMapping(
            value = "/OperationDefinition/{id}",
            produces = {"application/json", "application/fhir+json"})
    public ResponseEntity<byte[]> operationDefinition(@PathVariable("id") String id) throws java.io.IOException {
        var definition = FhirOperations.byId(id)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "OperationDefinition/" + id + " is not known to this server."));
        return ResponseEntity.ok()
                .contentType(FhirExceptionHandler.FHIR_JSON)
                .body(new JsonParser().composeBytes(definition));
    }
}
