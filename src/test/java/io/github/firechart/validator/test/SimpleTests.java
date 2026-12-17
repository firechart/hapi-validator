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
        assertEquals("Patient", FhirUtil.peekResourceType(parsed.resourceBytes));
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
}
