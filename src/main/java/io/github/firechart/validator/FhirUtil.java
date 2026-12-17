package io.github.firechart.validator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.hl7.fhir.r4.model.Bundle;

public class FhirUtil {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /// Result of {@link #parseValidateRequestBody}: the resource to validate (if any), plus the
    /// other input parameters of the operation when the body was a {@code Parameters} resource
    /// (see {@link FhirOperations}).
    public static class ParsedValidateRequest {
        /// The resource to validate, as raw JSON bytes. {@code null} when the body was a
        /// {@code Parameters} resource with no {@code resource} part (the "validate the
        /// currently stored resource by id" case, which this service - having no resource
        /// store - cannot fulfil).
        public byte[] resourceBytes;
        /// The {@code mode} input parameter (create | update | delete), or {@code null} if absent.
        public String mode;
        /// The {@code profile} input parameter (0..1 per the spec), or {@code null} if absent.
        /// If the body carries more than one {@code profile} part (not spec-conformant), the last
        /// one wins.
        public String profile;
        /// The {@code tx} input parameter, or {@code null} if absent.
        public Boolean tx;
        /// The {@code level} input parameter, or {@code null} if absent.
        public String level;
        /// The {@code language} input parameter, or {@code null} if absent.
        public String language;
    }

    /// Parses the body of a `$validate` or `$validate-bundle` request (see {@link FhirOperations}).
    /// As for any FHIR operation, the body may either be the resource to validate directly, or a
    /// {@code Parameters} resource wrapping {@code resource} and the other input parameters. Both
    /// forms are accepted here; the plain-resource form is the common case and is returned
    /// unchanged (no round-trip through a FHIR model), so it is not affected by unwrapping logic.
    public static ParsedValidateRequest parseValidateRequestBody(byte[] body) throws java.io.IOException {
        var result = new ParsedValidateRequest();
        var node = OBJECT_MAPPER.readTree(body);

        if (node.isObject() && "Parameters".equals(textOrNull(node.get("resourceType")))) {
            var parameters = node.get("parameter");
            if (parameters != null && parameters.isArray()) {
                for (var part : parameters) {
                    if (!part.isObject()) continue;
                    var name = textOrNull(part.get("name"));
                    if (name == null) continue;
                    switch (name) {
                        case "resource" -> {
                            var resourceNode = part.get("resource");
                            if (resourceNode != null && resourceNode.isObject()) {
                                result.resourceBytes = OBJECT_MAPPER.writeValueAsBytes(resourceNode);
                            }
                        }
                        case "mode" -> result.mode = firstText(part, "valueCode", "valueString");
                        case "profile" -> {
                            var value = firstText(part, "valueCanonical", "valueUri", "valueString");
                            if (value != null) result.profile = value;
                        }
                        case "tx" -> {
                            var value = part.get("valueBoolean");
                            if (value != null && value.isBoolean()) result.tx = value.asBoolean();
                        }
                        case "level" -> result.level = firstText(part, "valueCode", "valueString");
                        case "language" -> result.language = firstText(part, "valueCode", "valueString");
                        default -> {
                            /* ignore unrecognized parameters */
                        }
                    }
                }
            }
        } else {
            result.resourceBytes = body;
        }
        return result;
    }

    /// Reads the {@code resourceType} of a FHIR resource without fully parsing it. Returns
    /// {@code null} if the bytes aren't a JSON object or have no {@code resourceType} field,
    /// leaving any structural complaint to the real validator rather than duplicating it here.
    public static String peekResourceType(byte[] resourceBytes) {
        try {
            var node = OBJECT_MAPPER.readTree(resourceBytes);
            if (node.isObject()) {
                return textOrNull(node.get("resourceType"));
            }
        } catch (java.io.IOException ignored) {
            // Malformed JSON: let the validator report it properly.
        }
        return null;
    }

    private static String textOrNull(JsonNode node) {
        return (node != null && node.isTextual()) ? node.asText() : null;
    }

    private static String firstText(JsonNode parameterPart, String... fieldNames) {
        for (var fieldName : fieldNames) {
            var value = textOrNull(parameterPart.get(fieldName));
            if (value != null) return value;
        }
        return null;
    }

    /// Checks that the value is a well-formed BCP 47 language tag and returns it in the canonical
    /// form ({@code de-de} -> {@code de-DE}).
    ///
    /// @throws IllegalArgumentException if it is not
    public static String checkLanguageTag(String tag) {
        try {
            var locale = new java.util.Locale.Builder().setLanguageTag(tag).build();
            if (locale.getLanguage().isEmpty()) {
                throw new IllegalArgumentException("Invalid 'language' parameter: '" + tag + "' has no language.");
            }
            return locale.toLanguageTag();
        } catch (java.util.IllformedLocaleException e) {
            throw new IllegalArgumentException("Invalid 'language' parameter: '" + tag
                    + "' is not a language tag (expected e.g. 'de' or 'de-DE').");
        }
    }

    public static org.hl7.fhir.r4.model.OperationOutcome exceptionToOutcome(Exception e) {
        var op = new org.hl7.fhir.r4.model.OperationOutcome();
        op.addIssue()
                .setSeverity(org.hl7.fhir.r4.model.OperationOutcome.IssueSeverity.FATAL)
                .setCode(org.hl7.fhir.r4.model.OperationOutcome.IssueType.EXCEPTION)
                .getDetails()
                .setText(e.getMessage() != null ? e.getMessage() : e.getClass().getName());
        return op;
    }

    /// Removes the top-level {@code text} (narrative) field from a FHIR resource JSON byte array.
    /// Narrative is human-readable prose that HAPI XHTML-parses during the load phase; stripping
    /// it before validation eliminates that parse cost without affecting structural validation.
    public static byte[] stripNarrative(byte[] resourceJson) throws java.io.IOException {
        var node = OBJECT_MAPPER.readTree(resourceJson);
        if (node.isObject()) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) node).remove("text");
        }
        return OBJECT_MAPPER.writeValueAsBytes(node);
    }

    /// Parses a UTF-8 encoded byte array into a strongly-typed FHIR R4 {@link Bundle}. Unlike
    /// {@link #splitBundle}, this requires the whole bundle (including every entry's resource)
    /// to be well-formed, since it is parsed by HAPI's own FHIR-aware parser rather than a
    /// lenient, generic JSON reader.
    public static Bundle parseBundle(byte[] bundleBytes) throws Exception {
        if (bundleBytes == null || bundleBytes.length == 0) {
            throw new Exception("The Bundle array cannot be null or empty");
        }
        var resource = new org.hl7.fhir.r4.formats.JsonParser().parse(bundleBytes);
        if (!(resource instanceof Bundle bundle)) {
            throw new Exception("The 'resourceType' property is missing or is not 'Bundle'.");
        }
        return bundle;
    }

    /// Accepts a UTF-8 encoded byte array that is assumed to be a FHIR Bundle
    /// and returns a list of individual resources within the Bundle, also as UTF-8 encoded byte arrays
    ///
    /// Important! It is assumed that some resources may be invalid
    /// (contain empty elements or don't have content at all)
    public static List<FhirEntryLax> splitBundle(byte[] bundleBytes) throws Exception {
        var result = new ArrayList<FhirEntryLax>();

        if (bundleBytes == null || bundleBytes.length == 0) {
            throw new Exception("The Bundle array cannot be null or empty");
        }
        var map = OBJECT_MAPPER.readValue(bundleBytes, Map.class);
        if (map == null) {
            throw new Exception("Failed to parse FHIR bundle. The root object is null or is not an object.");
        }
        if (!map.containsKey("resourceType") || !("Bundle".equals(map.get("resourceType")))) {
            throw new Exception("The 'resourceType' property is missing or is not 'Bundle'.");
        }
        if (!map.containsKey("type")) {
            throw new Exception("The 'type' property is missing in the FHIR bundle.");
        }
        if (!map.containsKey("entry")) {
            throw new Exception("The 'entry' property is missing in the FHIR bundle.");
        }

        if (!(map.get("entry") instanceof List<?> entryArray)) {
            throw new Exception("The 'entry' element is null or is not an array.");
        }

        for (var i = 0; i < entryArray.size(); i++) {
            var entryLax = new FhirEntryLax();

            var entryObj = entryArray.get(i);
            if (!(entryObj instanceof Map<?, ?> entryMap)) {
                throw new Exception("Bundle entry " + i + ": the 'entry' item should be an object.");
            }

            if (entryMap.get("resource") instanceof Map<?, ?> resourceMap) {
                entryLax.resourceByteArray = OBJECT_MAPPER.writeValueAsBytes(resourceMap);
            } else {
                entryLax.resourceByteArray = "{}".getBytes(StandardCharsets.UTF_8);
            }

            var fullUrl = entryMap.get("fullUrl");
            if (fullUrl != null) {
                entryLax.fullUrl = fullUrl.toString();
            }
            result.add(entryLax);
        }
        return result;
    }
}
