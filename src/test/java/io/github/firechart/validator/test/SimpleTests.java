package io.github.firechart.validator.test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.firechart.validator.FhirUtil;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

public class SimpleTests {
    @Test
    public void testSplitBundle() throws Throwable {
        var listOfFiles = TestUtils.listResourceFiles();
        for (var i = 0; i < listOfFiles.size(); i++) {
            var file = listOfFiles.get(i);
            if (file.getPath().contains("Bundle")) {
                var bundleBytes = TestUtils.loadResource(file.getPath());
                var entries = FhirUtil.splitBundle(bundleBytes);
                var s = entries;
            }
        }
    }

    @Test
    public void parseValidateRequestBody_parameters_readsAllInputParameters() throws Throwable {
        var body = """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "resource", "resource": { "resourceType": "Patient" } },
                    { "name": "mode", "valueCode": "create" },
                    { "name": "profile", "valueUri": "http://example.org/StructureDefinition/p" },
                    { "name": "tx", "valueBoolean": false },
                    { "name": "level", "valueCode": "error" }
                  ]
                }
                """.getBytes(StandardCharsets.UTF_8);

        var parsed = FhirUtil.parseValidateRequestBody(body);

        assertNotNull(parsed.resourceBytes);
        assertEquals("Patient", parsed.resourceType);
        assertEquals("create", parsed.mode);
        assertEquals("http://example.org/StructureDefinition/p", parsed.profile);
        assertEquals(Boolean.FALSE, parsed.tx);
        assertEquals("error", parsed.level);
    }

    @Test
    public void parseValidateRequestBody_bareResource_isReturnedUnchanged() throws Throwable {
        var body = "{ \"resourceType\": \"Patient\" }".getBytes(StandardCharsets.UTF_8);

        var parsed = FhirUtil.parseValidateRequestBody(body);

        assertArrayEquals(body, parsed.resourceBytes);
        assertNull(parsed.tx);
        assertNull(parsed.level);
    }

    /// The narrative is blanked out, whatever its place in the resource; everything else stays
    /// where it was, so that the validator reports positions in the JSON that was sent.
    @Test
    public void prepareResource_blanksTheNarrative_andKeepsPositions() throws Throwable {
        var narrative = "\"text\": { \"status\": \"generated\", \"div\": \"<div>a, \\\"b\\\" } {</div>\" }";
        var cases = new String[] {
            "{ \"resourceType\": \"Patient\", " + narrative + ", \"id\": \"p1\", \"active\": true }",
            "{ \"resourceType\": \"Patient\", \"id\": \"p1\", \"active\": true, " + narrative + " }",
            "{ " + narrative + ", \"resourceType\": \"Patient\", \"id\": \"p1\", \"active\": true }",
            "{\n  \"resourceType\": \"Patient\",\n  \"id\": \"p1\",\n  \"active\": true\n  ,\n  " + narrative + "\n}",
            "{\"resourceType\":\"Patient\",\"id\":\"p1\",\"name\":[{\"text\":\"kept\"}],\"active\":true," + narrative
                    + "}",
        };
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        for (var json : cases) {
            var source = json.getBytes(StandardCharsets.UTF_8);
            var original = source.clone();

            var prepared = FhirUtil.prepareResource(source, true);

            assertEquals("Patient", prepared.resourceType(), json);
            assertArrayEquals(original, source, "the bytes of the request must not be changed");
            assertEquals(source.length, prepared.bytes().length, json);
            var expected = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(source);
            expected.remove("text");
            assertEquals(expected, mapper.readTree(prepared.bytes()), json);
            // Same lines, and the same offset for what was not blanked.
            var result = new String(prepared.bytes(), StandardCharsets.UTF_8);
            assertEquals(json.lines().count(), result.lines().count(), json);
            assertEquals(json.indexOf("\"active\""), result.indexOf("\"active\""), json);
        }
    }

    @Test
    public void prepareResource_narrativeOnly_leavesAnEmptyObject() throws Throwable {
        var prepared =
                FhirUtil.prepareResource("{ \"text\": { \"div\": \"x\" } }".getBytes(StandardCharsets.UTF_8), true);

        assertNull(prepared.resourceType());
        assertEquals("{}", new String(prepared.bytes(), StandardCharsets.UTF_8).replace(" ", ""));
    }

    @Test
    public void prepareResource_withoutNarrative_returnsTheSameBytes() throws Throwable {
        var body = "{ \"resourceType\": \"Patient\", \"name\": [ { \"text\": \"kept\" } ] }"
                .getBytes(StandardCharsets.UTF_8);

        org.junit.jupiter.api.Assertions.assertSame(
                body, FhirUtil.prepareResource(body, true).bytes());
    }

    @Test
    public void prepareResource_otherEncodings_areHandled() throws Throwable {
        var json = "{ \"resourceType\": \"Patient\", \"text\": { \"div\": \"ü\" }, \"id\": \"p1\" }";
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var expected = mapper.readTree("{ \"resourceType\": \"Patient\", \"id\": \"p1\" }");

        // UTF-8 with a byte order mark: the mark is blanked out as well.
        var utf8 = json.getBytes(StandardCharsets.UTF_8);
        var withBom = new byte[utf8.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(utf8, 0, withBom, 3, utf8.length);
        var prepared = FhirUtil.prepareResource(withBom, true);
        assertEquals("Patient", prepared.resourceType());
        assertEquals(' ', prepared.bytes()[0]);
        assertEquals(expected, mapper.readTree(prepared.bytes()));

        // UTF-16 is turned into UTF-8.
        prepared = FhirUtil.prepareResource(json.getBytes(StandardCharsets.UTF_16LE), true);
        assertEquals("Patient", prepared.resourceType());
        assertEquals(expected, mapper.readTree(new String(prepared.bytes(), StandardCharsets.UTF_8)));
    }

    @Test
    public void prepareResource_malformedJson_isRejected() {
        var body = "{ \"resourceType\": \"Patient\", \"id\": ".getBytes(StandardCharsets.UTF_8);

        org.junit.jupiter.api.Assertions.assertThrows(
                java.io.IOException.class, () -> FhirUtil.prepareResource(body, true));
    }

    /// Entries are slices of the Bundle: no narrative, the resource type read on the way, and one
    /// entry per item whatever is in it.
    @Test
    public void splitBundle_preparesEveryEntry() throws Throwable {
        var bundle = """
                {
                  "resourceType": "Bundle",
                  "type": "batch",
                  "entry": [
                    { "fullUrl": "urn:uuid:1",
                      "resource": { "resourceType": "Patient", "text": { "div": "<div>x</div>" }, "id": "p1" } },
                    { "resource": { "id": "o1", "resourceType": "Observation",
                                    "code": { "text": "kept" }, "text": { "div": "y" } },
                      "fullUrl": "urn:uuid:2" },
                    { "fullUrl": "urn:uuid:3" },
                    { "fullUrl": "urn:uuid:4", "resource": "not an object" }
                  ]
                }
                """.getBytes(StandardCharsets.UTF_8);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        var entries = FhirUtil.splitBundle(bundle);

        assertEquals(4, entries.size());
        assertEquals("Patient", entries.get(0).getResourceType());
        assertEquals("urn:uuid:1", entries.get(0).getFullUrl());
        assertEquals(
                mapper.readTree("{ \"resourceType\": \"Patient\", \"id\": \"p1\" }"),
                mapper.readTree(entries.get(0).getResourceByteArray()));
        assertEquals("Observation", entries.get(1).getResourceType());
        assertEquals("urn:uuid:2", entries.get(1).getFullUrl());
        assertEquals(
                mapper.readTree(
                        "{ \"id\": \"o1\", \"resourceType\": \"Observation\", \"code\": { \"text\": \"kept\" } }"),
                mapper.readTree(entries.get(1).getResourceByteArray()));
        assertEquals("{}", entries.get(2).getResourceJson());
        assertNull(entries.get(2).getResourceType());
        assertEquals("{}", entries.get(3).getResourceJson());
        assertEquals("urn:uuid:4", entries.get(3).getFullUrl());
    }

    @Test
    public void splitBundle_notABundle_isRejected() {
        var cases = new String[] {
            "[]",
            "{ \"resourceType\": \"Patient\" }",
            "{ \"resourceType\": \"Bundle\", \"entry\": [] }",
            "{ \"resourceType\": \"Bundle\", \"type\": \"batch\" }",
            "{ \"resourceType\": \"Bundle\", \"type\": \"batch\", \"entry\": {} }",
            "{ \"resourceType\": \"Bundle\", \"type\": \"batch\", \"entry\": [ 1 ] }",
        };
        for (var json : cases) {
            org.junit.jupiter.api.Assertions.assertThrows(
                    IllegalArgumentException.class,
                    () -> FhirUtil.splitBundle(json.getBytes(StandardCharsets.UTF_8)),
                    json);
        }
    }

    @Test
    public void parseValidateBundleRequestBody_parameters_unwrapsTheBundle() throws Throwable {
        var body = """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "tx", "valueBoolean": true },
                    { "name": "resource", "resource": {
                        "resourceType": "Bundle", "type": "batch",
                        "entry": [ { "resource": { "resourceType": "Patient" } } ] } }
                  ]
                }
                """.getBytes(StandardCharsets.UTF_8);

        var parsed = FhirUtil.parseValidateBundleRequestBody(body, null, true);

        assertEquals(Boolean.TRUE, parsed.tx);
        assertEquals(1, parsed.entries.size());
        assertEquals("Patient", parsed.entries.get(0).getResourceType());
    }

    /// The narrative stays when it is not to be stripped; the query string wins over the body.
    @Test
    public void stripNarrative_isDecidedByQueryThenBodyThenDefault() throws Throwable {
        var resource = "{ \"resourceType\": \"Patient\", \"text\": { \"div\": \"<div>x</div>\" } }";
        var bare = resource.getBytes(StandardCharsets.UTF_8);

        var kept = FhirUtil.parseValidateRequestBody(bare, null, false);
        org.junit.jupiter.api.Assertions.assertSame(bare, kept.resourceBytes);
        org.junit.jupiter.api.Assertions.assertFalse(kept.narrativeStripped);
        org.junit.jupiter.api.Assertions.assertTrue(
                FhirUtil.parseValidateRequestBody(bare, null, true).narrativeStripped);
        org.junit.jupiter.api.Assertions.assertTrue(
                FhirUtil.parseValidateRequestBody(bare, true, false).narrativeStripped);
        org.junit.jupiter.api.Assertions.assertFalse(
                FhirUtil.parseValidateRequestBody(bare, false, true).narrativeStripped);

        var wrapped = ("{ \"resourceType\": \"Parameters\", \"parameter\": ["
                        + "{ \"name\": \"strip-narrative\", \"valueBoolean\": false },"
                        + "{ \"name\": \"resource\", \"resource\": " + resource + " } ] }")
                .getBytes(StandardCharsets.UTF_8);
        var fromBody = FhirUtil.parseValidateRequestBody(wrapped, null, true);
        org.junit.jupiter.api.Assertions.assertFalse(fromBody.narrativeStripped);
        org.junit.jupiter.api.Assertions.assertTrue(
                new String(fromBody.resourceBytes, StandardCharsets.UTF_8).contains("<div>x</div>"));
        org.junit.jupiter.api.Assertions.assertTrue(
                FhirUtil.parseValidateRequestBody(wrapped, true, true).narrativeStripped);

        // A resource without a narrative is never marked: the validator may say that it has none.
        var plain = "{ \"resourceType\": \"Patient\" }".getBytes(StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assertions.assertFalse(
                FhirUtil.parseValidateRequestBody(plain, true, true).narrativeStripped);

        var bundle = ("{ \"resourceType\": \"Bundle\", \"type\": \"batch\", \"entry\": [ { \"resource\": " + resource
                        + " }, { \"resource\": { \"resourceType\": \"Patient\" } } ] }")
                .getBytes(StandardCharsets.UTF_8);
        var stripped = FhirUtil.splitBundle(bundle, true);
        org.junit.jupiter.api.Assertions.assertTrue(stripped.get(0).isNarrativeStripped());
        org.junit.jupiter.api.Assertions.assertFalse(stripped.get(1).isNarrativeStripped());
        var untouched = FhirUtil.splitBundle(bundle, false);
        org.junit.jupiter.api.Assertions.assertFalse(untouched.get(0).isNarrativeStripped());
        org.junit.jupiter.api.Assertions.assertTrue(
                untouched.get(0).getResourceJson().contains("<div>x</div>"));
    }
}
