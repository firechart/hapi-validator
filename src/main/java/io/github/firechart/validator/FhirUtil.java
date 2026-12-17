package io.github.firechart.validator;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.hl7.fhir.r4.model.Bundle;

public class FhirUtil {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final JsonFactory JSON_FACTORY = OBJECT_MAPPER.getFactory();

    /// Result of {@link #parseValidateRequestBody}: the resource to validate (if any), plus the
    /// other input parameters of the operation when the body was a {@code Parameters} resource
    /// (see {@link FhirOperations}).
    public static class ParsedValidateRequest {
        /// The resource to validate, as JSON bytes prepared for the validator (see
        /// {@link #prepareResource}). Not set for `$validate-bundle`. {@code null} when the body was a
        /// {@code Parameters} resource with no {@code resource} part (the "validate the
        /// currently stored resource by id" case, which this service - having no resource
        /// store - cannot fulfil).
        public byte[] resourceBytes;
        /// The {@code resourceType} of that resource, or {@code null} if it has none.
        public String resourceType;
        /// For `$validate-bundle`: the entries of the Bundle, each prepared for the validator.
        public List<FhirEntryLax> entries;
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
        /// The {@code strip-narrative} input parameter, or {@code null} if absent.
        public Boolean stripNarrative;
        /// Whether the resource had a narrative that was taken out. Not set for `$validate-bundle`,
        /// where every entry has its own.
        public boolean narrativeStripped;
    }

    /// A resource that is ready for the validator: its JSON, with the narrative blanked out if that
    /// was asked for, and the resource type that was read on the way ({@code null} if the JSON has
    /// none). {@code narrativeStripped} tells whether the resource had a narrative that was taken
    /// out: the validator must then not complain that there is none.
    public record PreparedResource(byte[] bytes, String resourceType, boolean narrativeStripped) {}

    /// Parses the body of a `$validate` request (see {@link FhirOperations}). As for any FHIR
    /// operation, the body may either be the resource to validate directly, or a
    /// {@code Parameters} resource wrapping {@code resource} and the other input parameters.
    ///
    /// The plain-resource form is the common case. It is read in one streaming pass and never
    /// turned into a tree or written out again: the bytes handed to the validator are the bytes of
    /// the request, with the narrative blanked out (see {@link #prepareResource}).
    ///
    /// @param stripNarrative the {@code strip-narrative} parameter of the query string, or
    ///     {@code null} if it has none; takes precedence over the one in a {@code Parameters} body
    /// @param stripByDefault what to do when the request does not say
    public static ParsedValidateRequest parseValidateRequestBody(
            byte[] body, Boolean stripNarrative, boolean stripByDefault) throws IOException {
        var result = new ParsedValidateRequest();
        var scan = scanResource(body);
        if (!"Parameters".equals(scan.resourceType)) {
            var prepared = prepared(scan, stripNarrative != null ? stripNarrative : stripByDefault);
            result.resourceBytes = prepared.bytes();
            result.resourceType = prepared.resourceType();
            result.narrativeStripped = prepared.narrativeStripped();
            return result;
        }
        var resourceNode = readParameters(body, result);
        if (resourceNode != null) {
            result.resourceType = textOrNull(resourceNode.get("resourceType"));
            if (strip(stripNarrative, result, stripByDefault)) {
                result.narrativeStripped = resourceNode.remove("text") != null;
            }
            result.resourceBytes = OBJECT_MAPPER.writeValueAsBytes(resourceNode);
        }
        return result;
    }

    /// Parses the body of a `$validate-bundle` request: a Bundle, or a {@code Parameters} resource
    /// wrapping it. The Bundle is split into its entries on the way (see {@link #splitBundle}), so
    /// that it is read only once. {@code entries} is {@code null} when the body was a
    /// {@code Parameters} resource with no {@code resource} part.
    ///
    /// @throws IllegalArgumentException if the resource is not a usable Bundle
    public static ParsedValidateRequest parseValidateBundleRequestBody(
            byte[] body, Boolean stripNarrative, boolean stripByDefault) throws IOException {
        var result = new ParsedValidateRequest();
        var scan = scanBundle(body, stripNarrative != null ? stripNarrative : stripByDefault);
        if (!"Parameters".equals(scan.resourceType)) {
            result.resourceType = scan.resourceType;
            result.entries = entriesOf(scan);
            return result;
        }
        var resourceNode = readParameters(body, result);
        if (resourceNode != null) {
            result.resourceType = textOrNull(resourceNode.get("resourceType"));
            result.entries = entriesOf(scanBundle(
                    OBJECT_MAPPER.writeValueAsBytes(resourceNode), strip(stripNarrative, result, stripByDefault)));
        }
        return result;
    }

    /// {@link #parseValidateRequestBody(byte[], Boolean, boolean)} for a request that does not say
    /// what to do with the narrative: it is taken out.
    public static ParsedValidateRequest parseValidateRequestBody(byte[] body) throws IOException {
        return parseValidateRequestBody(body, null, true);
    }

    /// The query string first, then the {@code Parameters} body, then the default.
    private static boolean strip(Boolean query, ParsedValidateRequest parsed, boolean byDefault) {
        if (query != null) return query;
        return parsed.stripNarrative != null ? parsed.stripNarrative : byDefault;
    }

    /// Reads the input parameters of a {@code Parameters} body into {@code result} and returns the
    /// {@code resource} part, or {@code null} if there is none. This is the only place where a
    /// request is turned into a tree.
    private static ObjectNode readParameters(byte[] body, ParsedValidateRequest result) throws IOException {
        ObjectNode resource = null;
        var parameters = OBJECT_MAPPER.readTree(body).get("parameter");
        if (parameters == null || !parameters.isArray()) {
            return null;
        }
        for (var part : parameters) {
            if (!part.isObject()) continue;
            var name = textOrNull(part.get("name"));
            if (name == null) continue;
            switch (name) {
                case "resource" -> {
                    if (part.get("resource") instanceof ObjectNode resourceNode) {
                        resource = resourceNode;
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
                case "strip-narrative" -> {
                    var value = part.get("valueBoolean");
                    if (value != null && value.isBoolean()) result.stripNarrative = value.asBoolean();
                }
                default -> {
                    /* ignore unrecognized parameters */
                }
            }
        }
        return resource;
    }

    /// Prepares a resource for the validator in one streaming pass over its JSON: reads the
    /// {@code resourceType} and, if {@code stripNarrative} is set, blanks out the top-level
    /// {@code text} (narrative).
    ///
    /// Narrative is human-readable prose that the validator XHTML-parses during the load phase;
    /// taking it out removes that cost without affecting structural validation. It is overwritten
    /// with spaces rather than cut out, so nothing is parsed into a tree or written out again, and
    /// every other element keeps its line and column: the positions the validator reports are
    /// positions in the JSON that was sent. Without a narrative the bytes are returned as they are.
    ///
    /// @throws IOException if the bytes are not well-formed JSON
    public static PreparedResource prepareResource(byte[] resourceJson, boolean stripNarrative) throws IOException {
        return prepared(scanResource(resourceJson), stripNarrative);
    }

    /// What one pass over a resource found: its type, and where its narrative is.
    private static final class ResourceScan {
        byte[] source;
        String resourceType;
        /// The range to blank out: the {@code text} field with one of its commas. -1 if none.
        int blankFrom = -1;
        int blankTo = -1;
    }

    private static ResourceScan scanResource(byte[] bytes) throws IOException {
        var scan = scanResourceOnce(bytes);
        // No byte offsets: the JSON is not UTF-8 (UTF-16 or UTF-32, which Jackson detects).
        return scan != null ? scan : scanResourceOnce(toUtf8(bytes));
    }

    private static ResourceScan scanResourceOnce(byte[] bytes) throws IOException {
        try (var parser = JSON_FACTORY.createParser(bytes)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                // Not an object: nothing to prepare, the validator says what is wrong with it.
                parser.skipChildren();
                var scan = new ResourceScan();
                scan.source = bytes;
                return scan;
            }
            if (parser.currentTokenLocation().getByteOffset() < 0) {
                return null;
            }
            return scanResourceObject(parser, bytes);
        }
    }

    /// Reads one resource object: the parser is on its START_OBJECT and is left on its END_OBJECT.
    /// Only the top level is looked at, everything below is skipped without being materialized.
    private static ResourceScan scanResourceObject(JsonParser parser, byte[] source) throws IOException {
        var scan = new ResourceScan();
        scan.source = source;
        var token = parser.nextToken();
        while (token == JsonToken.FIELD_NAME) {
            var name = parser.currentName();
            int nameStart = (int) parser.currentTokenLocation().getByteOffset();
            var value = parser.nextToken();
            if ("resourceType".equals(name)) {
                scan.resourceType = value == JsonToken.VALUE_STRING ? parser.getText() : null;
            }
            parser.skipChildren();
            token = parser.nextToken();
            if ("text".equals(name) && scan.blankFrom < 0) {
                // Up to the next token: the name of the next field, or the end of the resource.
                scan.blankTo = (int) parser.currentTokenLocation().getByteOffset();
                scan.blankFrom = nameStart;
                if (token != JsonToken.FIELD_NAME) {
                    // The last field: the comma to take out is the one in front of it, if any.
                    int i = nameStart - 1;
                    while (i >= 0 && isJsonWhitespace(source[i])) i--;
                    if (i >= 0 && source[i] == ',') scan.blankFrom = i;
                }
            }
        }
        return scan;
    }

    private static PreparedResource prepared(ResourceScan scan, boolean stripNarrative) {
        var bytes = scan.source;
        boolean bom = hasUtf8Bom(bytes);
        boolean strip = stripNarrative && scan.blankFrom >= 0;
        if (!strip && !bom) {
            return new PreparedResource(bytes, scan.resourceType, false);
        }
        var copy = bytes.clone();
        if (bom) {
            blank(copy, 0, UTF8_BOM_LENGTH);
        }
        if (strip) {
            blank(copy, scan.blankFrom, scan.blankTo);
        }
        return new PreparedResource(copy, scan.resourceType, strip);
    }

    /// Overwrites the range with spaces. Line breaks stay: a JSON string cannot contain one, so
    /// those in the range are between tokens, and keeping them keeps the line numbers.
    private static void blank(byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) {
            if (bytes[i] != '\n' && bytes[i] != '\r') {
                bytes[i] = ' ';
            }
        }
    }

    private static boolean isJsonWhitespace(byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t';
    }

    private static final int UTF8_BOM_LENGTH = 3;

    private static boolean hasUtf8Bom(byte[] bytes) {
        return bytes.length >= UTF8_BOM_LENGTH
                && bytes[0] == (byte) 0xEF
                && bytes[1] == (byte) 0xBB
                && bytes[2] == (byte) 0xBF;
    }

    private static byte[] toUtf8(byte[] json) throws IOException {
        return OBJECT_MAPPER.writeValueAsBytes(OBJECT_MAPPER.readTree(json));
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

    /// Splits a FHIR Bundle (UTF-8 JSON) into its entries. The Bundle is read in one streaming pass
    /// and is never turned into a tree: every entry gets the bytes of its resource as they are in
    /// the Bundle, prepared for the validator on the way (see {@link #prepareResource}): without
    /// its narrative if {@code stripNarrative} is set.
    ///
    /// Only the Bundle itself has to be sound. The resources may be invalid (contain empty
    /// elements, or be missing altogether): that is for the validator to report, entry by entry.
    ///
    /// @throws IllegalArgumentException if the JSON is not a usable Bundle
    /// @throws IOException if the bytes are not well-formed JSON
    public static List<FhirEntryLax> splitBundle(byte[] bundleBytes, boolean stripNarrative) throws IOException {
        if (bundleBytes == null || bundleBytes.length == 0) {
            throw new IllegalArgumentException("The Bundle array cannot be null or empty");
        }
        return entriesOf(scanBundle(bundleBytes, stripNarrative));
    }

    /// {@link #splitBundle(byte[], boolean)} without the narratives.
    public static List<FhirEntryLax> splitBundle(byte[] bundleBytes) throws IOException {
        return splitBundle(bundleBytes, true);
    }

    /// What one pass over a Bundle found.
    private static final class BundleScan {
        boolean isObject;
        String resourceType;
        boolean hasType;
        boolean hasEntry;
        /// {@code null} if {@code entry} is not an array.
        List<FhirEntryLax> entries;
        /// The first entry that is not an object, if any.
        String entryError;
    }

    private static List<FhirEntryLax> entriesOf(BundleScan scan) {
        if (!scan.isObject) {
            throw new IllegalArgumentException(
                    "Failed to parse FHIR bundle. The root object is null or is not an object.");
        }
        if (!"Bundle".equals(scan.resourceType)) {
            throw new IllegalArgumentException("The 'resourceType' property is missing or is not 'Bundle'.");
        }
        if (!scan.hasType) {
            throw new IllegalArgumentException("The 'type' property is missing in the FHIR bundle.");
        }
        if (!scan.hasEntry) {
            throw new IllegalArgumentException("The 'entry' property is missing in the FHIR bundle.");
        }
        if (scan.entries == null) {
            throw new IllegalArgumentException("The 'entry' element is null or is not an array.");
        }
        if (scan.entryError != null) {
            throw new IllegalArgumentException(scan.entryError);
        }
        return scan.entries;
    }

    private static BundleScan scanBundle(byte[] bytes, boolean stripNarrative) throws IOException {
        var scan = scanBundleOnce(bytes, stripNarrative);
        // No byte offsets: the JSON is not UTF-8 (UTF-16 or UTF-32, which Jackson detects).
        return scan != null ? scan : scanBundleOnce(toUtf8(bytes), stripNarrative);
    }

    private static BundleScan scanBundleOnce(byte[] bytes, boolean stripNarrative) throws IOException {
        var scan = new BundleScan();
        try (var parser = JSON_FACTORY.createParser(bytes)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                parser.skipChildren();
                return scan;
            }
            if (parser.currentTokenLocation().getByteOffset() < 0) {
                return null;
            }
            scan.isObject = true;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                var name = parser.currentName();
                var value = parser.nextToken();
                switch (name) {
                    case "resourceType" ->
                        scan.resourceType = value == JsonToken.VALUE_STRING ? parser.getText() : null;
                    case "type" -> scan.hasType = true;
                    case "entry" -> {
                        scan.hasEntry = true;
                        scan.entries = value == JsonToken.START_ARRAY
                                ? readEntries(parser, bytes, scan, stripNarrative)
                                : null;
                    }
                    default -> {
                        /* of no interest here */
                    }
                }
                parser.skipChildren();
            }
        }
        return scan;
    }

    /// Reads {@code Bundle.entry}: the parser is on its START_ARRAY and is left on its END_ARRAY.
    private static List<FhirEntryLax> readEntries(
            JsonParser parser, byte[] source, BundleScan scan, boolean stripNarrative) throws IOException {
        var entries = new ArrayList<FhirEntryLax>();
        for (var token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
            if (token != JsonToken.START_OBJECT) {
                if (scan.entryError == null) {
                    scan.entryError = "Bundle entry " + entries.size() + ": the 'entry' item should be an object.";
                }
                parser.skipChildren();
                entries.add(emptyEntry());
                continue;
            }
            var entry = emptyEntry();
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                var name = parser.currentName();
                var value = parser.nextToken();
                if ("resource".equals(name) && value == JsonToken.START_OBJECT) {
                    int start = (int) parser.currentTokenLocation().getByteOffset();
                    var resource = scanResourceObject(parser, source);
                    int end = (int) parser.currentTokenLocation().getByteOffset() + 1;
                    var bytes = Arrays.copyOfRange(source, start, end);
                    entry.narrativeStripped = stripNarrative && resource.blankFrom >= 0;
                    if (entry.narrativeStripped) {
                        blank(bytes, resource.blankFrom - start, resource.blankTo - start);
                    }
                    entry.resourceByteArray = bytes;
                    entry.resourceType = resource.resourceType;
                } else if ("fullUrl".equals(name) && value.isScalarValue() && value != JsonToken.VALUE_NULL) {
                    entry.fullUrl = parser.getText();
                } else {
                    parser.skipChildren();
                }
            }
            entries.add(entry);
        }
        return entries;
    }

    /// An entry without a resource is validated as an empty one, so that it still gets its slot in
    /// the response.
    private static FhirEntryLax emptyEntry() {
        var entry = new FhirEntryLax();
        entry.resourceByteArray = "{}".getBytes(StandardCharsets.UTF_8);
        return entry;
    }
}
