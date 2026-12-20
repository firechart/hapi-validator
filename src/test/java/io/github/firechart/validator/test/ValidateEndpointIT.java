package io.github.firechart.validator.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.firechart.validator.FhirOperations;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;

/// HTTP-layer tests for {@link io.github.firechart.validator.FhirValidationController}: the `$validate`
/// routes at all levels, `$validate-bundle`, `Parameters`-wrapped request bodies, the resourceType
/// mismatch check, error responses (always an OperationOutcome), and the `/metadata` and
/// `/OperationDefinition` resources that describe the operations. {@link IntegrationIT} exercises
/// {@code FhirValidator}/{@code FhirUtil} directly instead.
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"validator.poolSize=1", "validator.acquire-timeout=2s"})
@AutoConfigureRestTestClient
@Slf4j
class ValidateEndpointIT {

    @Autowired
    RestTestClient client;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static byte[] loadPatient() throws Exception {
        return Files.readAllBytes(Paths.get("src/test/resources/fhir/us-core/Patient-example.json"));
    }

    private ResponseEntity<String> post(String path, byte[] body) {
        return toResponseEntity(client.post()
                .uri(path)
                .contentType(MediaType.parseMediaType("application/fhir+json"))
                .body(body)
                .exchange()
                .returnResult(String.class));
    }

    private ResponseEntity<String> get(String path) {
        return toResponseEntity(client.get().uri(path).exchange().returnResult(String.class));
    }

    /// Asserts that an error response is an OperationOutcome and returns its first diagnostics text.
    private static String errorDiagnostics(ResponseEntity<String> response) throws Exception {
        assertEquals(
                MediaType.parseMediaType("application/fhir+json"),
                response.getHeaders().getContentType(),
                "errors must be reported as FHIR JSON");
        var outcome = MAPPER.readTree(response.getBody());
        assertEquals("OperationOutcome", outcome.get("resourceType").asText());
        return outcome.get("issue").get(0).get("diagnostics").asText();
    }

    private static ResponseEntity<String> toResponseEntity(EntityExchangeResult<String> result) {
        return ResponseEntity.status(result.getStatus())
                .headers(result.getResponseHeaders())
                .body(result.getResponseBody());
    }

    @Test
    void typeLevel_matchingResourceType_returnsOutcome() throws Exception {
        var response = post("/Patient/$validate", loadPatient());
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var outcome = MAPPER.readTree(response.getBody());
        assertEquals("OperationOutcome", outcome.get("resourceType").asText());
    }

    @Test
    void typeLevel_mismatchedResourceType_returns400WithClearMessage() throws Exception {
        var response = post("/Observation/$validate", loadPatient());
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        var detail = errorDiagnostics(response);
        assertTrue(
                detail.contains("Resource type mismatch"), "expected a resource type mismatch message, got: " + detail);
        assertTrue(
                detail.contains("Observation") && detail.contains("Patient"), "expected both type names in: " + detail);
    }

    @Test
    void instanceLevel_withBody_returnsOutcome() throws Exception {
        var response = post("/Patient/example/$validate", loadPatient());
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var outcome = MAPPER.readTree(response.getBody());
        assertEquals("OperationOutcome", outcome.get("resourceType").asText());
    }

    @Test
    void systemLevel_parametersWrappedResource_isUnwrappedAndValidated() throws Exception {
        var patientJson = new String(loadPatient(), StandardCharsets.UTF_8);
        var parametersJson = """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "resource", "resource": %s }
                  ]
                }
                """.formatted(patientJson);

        var response = post("/$validate", parametersJson.getBytes(StandardCharsets.UTF_8));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var outcome = MAPPER.readTree(response.getBody());
        assertEquals("OperationOutcome", outcome.get("resourceType").asText());
    }

    @Test
    void typeLevel_parametersWithoutResourcePart_returns400() throws Exception {
        var parametersJson = """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "mode", "valueCode": "create" }
                  ]
                }
                """;
        var response = post("/Patient/$validate", parametersJson.getBytes(StandardCharsets.UTF_8));
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertTrue(errorDiagnostics(response).contains("resource"));
    }

    @Test
    void typeLevel_parametersWithModeAndProfile_doesNotBreakValidation() throws Exception {
        var patientJson = new String(loadPatient(), StandardCharsets.UTF_8);
        var parametersJson = """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "resource", "resource": %s },
                    { "name": "mode", "valueCode": "update" },
                    { "name": "profile", "valueCanonical": "http://hl7.org/fhir/StructureDefinition/Patient" }
                  ]
                }
                """.formatted(patientJson);

        var response = post("/Patient/$validate", parametersJson.getBytes(StandardCharsets.UTF_8));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var outcome = MAPPER.readTree(response.getBody());
        assertEquals("OperationOutcome", outcome.get("resourceType").asText());
    }

    @Test
    void unknownProfile_returns400WithClearMessage() throws Exception {
        var profile = "http://example.org/fhir/StructureDefinition/no-such-profile|1.0.0";
        var response = post("/$validate?profile=" + profile, loadPatient());
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        var diagnostics = errorDiagnostics(response);
        assertTrue(diagnostics.contains(profile), diagnostics);
    }

    @Test
    void nonStandardValidate_stillWorksUnchanged() throws Exception {
        var response = post("/$validate", loadPatient());
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var outcome = MAPPER.readTree(response.getBody());
        assertEquals("OperationOutcome", outcome.get("resourceType").asText());
    }

    @Test
    void validateResource_blazeExternalValidatorContract_returnsOutcome() throws Exception {
        var response = post("/validateResource", loadPatient());
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var outcome = MAPPER.readTree(response.getBody());
        assertEquals("OperationOutcome", outcome.get("resourceType").asText());
    }

    @Test
    void typeLevel_parametersWithTxAndLevel_areAccepted() throws Exception {
        var patientJson = new String(loadPatient(), StandardCharsets.UTF_8);
        var parametersJson = """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "resource", "resource": %s },
                    { "name": "tx", "valueBoolean": false },
                    { "name": "level", "valueCode": "error" }
                  ]
                }
                """.formatted(patientJson);

        var response = post("/Patient/$validate", parametersJson.getBytes(StandardCharsets.UTF_8));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(
                "OperationOutcome",
                MAPPER.readTree(response.getBody()).get("resourceType").asText());
    }

    @Test
    void validateBundle_parametersWrappedBundle_returnsBatchResponse() throws Exception {
        var parametersJson = """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "resource", "resource": {
                        "resourceType": "Bundle", "type": "batch",
                        "entry": [ { "fullUrl": "urn:uuid:1", "resource": { "resourceType": "Patient" } } ] } },
                    { "name": "tx", "valueBoolean": false }
                  ]
                }
                """;

        var response = post("/$validate-bundle", parametersJson.getBytes(StandardCharsets.UTF_8));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var bundle = MAPPER.readTree(response.getBody());
        assertEquals("batch-response", bundle.get("type").asText());
        assertEquals(1, bundle.get("entry").size());
    }

    @Test
    void unknownPath_returns404OperationOutcome() throws Exception {
        var response = get("/no-such-endpoint");
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        errorDiagnostics(response);
    }

    @Test
    void metadata_declaresOwnOperationDefinitions() throws Exception {
        var response = get("/metadata");
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var cs = MAPPER.readTree(response.getBody());
        assertEquals("CapabilityStatement", cs.get("resourceType").asText());

        var rest = cs.get("rest").get(0);
        assertEquals(FhirOperations.VALIDATE_URL, operationDefinition(rest, "validate"));
        assertEquals(FhirOperations.VALIDATE_BUNDLE_URL, operationDefinition(rest, "validate-bundle"));

        var types = new java.util.ArrayList<String>();
        rest.get("resource").forEach(r -> {
            types.add(r.get("type").asText());
            assertEquals(FhirOperations.VALIDATE_URL, operationDefinition(r, "validate"));
        });
        assertTrue(types.contains("Patient"), "expected concrete resource types, e.g. Patient");
        assertFalse(types.contains("Resource"), "abstract types must not be listed");

        // One versioned canonical per configured guide (IPS and US Core in application.yaml).
        var guides = new java.util.ArrayList<String>();
        cs.get("implementationGuide").forEach(g -> guides.add(g.asText()));
        log.info("implementationGuide: {}", guides);
        assertEquals(2, guides.size(), "expected the configured guides only, got " + guides);
        assertTrue(guides.stream().anyMatch(g -> g.startsWith("http://hl7.org/fhir/us/core/ImplementationGuide/")));
        assertTrue(guides.stream().allMatch(g -> g.contains("|")), "canonicals must be versioned: " + guides);
    }

    @Test
    void operationDefinition_validate_isServedAndMatchesCapabilities() throws Exception {
        var response = get("/OperationDefinition/validate");
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var od = MAPPER.readTree(response.getBody());
        assertEquals("OperationDefinition", od.get("resourceType").asText());
        assertEquals(FhirOperations.VALIDATE_URL, od.get("url").asText());
        assertEquals("validate", od.get("code").asText());
        assertTrue(od.get("system").asBoolean()
                && od.get("type").asBoolean()
                && od.get("instance").asBoolean());
    }

    @Test
    void operationDefinition_unknown_returns404OperationOutcome() throws Exception {
        var response = get("/OperationDefinition/does-not-exist");
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertTrue(errorDiagnostics(response).contains("does-not-exist"));
    }

    @Autowired
    io.github.firechart.validator.ValidationEnginePool enginePool;

    @Test
    void overload_isRejectedWith503AndRetryAfter() throws Exception {
        // Take every place in the service: the engines and the whole queue.
        var admissions = new java.util.ArrayList<io.github.firechart.validator.ValidationEnginePool.Admission>();
        try {
            for (int i = 0; i < enginePool.size() + enginePool.queueSize(); i++) {
                admissions.add(enginePool.admit());
            }
            var response = post("/$validate", loadPatient());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
            assertEquals("5", response.getHeaders().getFirst("Retry-After"));
            assertTrue(errorDiagnostics(response).contains("overloaded"));

            var bundleResponse = post("/$validate-bundle", loadPatient());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, bundleResponse.getStatusCode());
        } finally {
            admissions.forEach(io.github.firechart.validator.ValidationEnginePool.Admission::close);
        }
        // The places are free again.
        assertEquals(HttpStatus.OK, post("/$validate", loadPatient()).getStatusCode());
    }

    @Test
    void noFreeEngineInTime_isRejectedWith503() throws Exception {
        // Hold the only engine: the request is admitted, waits for the acquire timeout and gives up.
        var engine = enginePool.acquire();
        try {
            var response = post("/$validate", loadPatient());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
            assertEquals("5", response.getHeaders().getFirst("Retry-After"));
            assertTrue(errorDiagnostics(response).contains("no validation engine became free"));
        } finally {
            enginePool.release(engine);
        }
        assertEquals(HttpStatus.OK, post("/$validate", loadPatient()).getStatusCode());
    }

    @Test
    void health_probesAreUp() throws Exception {
        for (var path : List.of("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness")) {
            var response = get(path);
            assertEquals(HttpStatus.OK, response.getStatusCode(), path);
            assertEquals("UP", MAPPER.readTree(response.getBody()).get("status").asText(), path);
        }
        // Nothing but health and info is exposed.
        assertEquals(HttpStatus.NOT_FOUND, get("/actuator/env").getStatusCode());
    }

    @Test
    void info_describesTheInstance() throws Exception {
        var response = get("/actuator/info");
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var validator = MAPPER.readTree(response.getBody()).get("validator");
        assertEquals("4.0.1", validator.get("fhirVersion").asText());
        assertEquals(1, validator.get("poolSize").asInt());
        assertEquals(2, validator.get("implementationGuides").size());
        assertTrue(validator.hasNonNull("appVersion") && validator.hasNonNull("hapiValidatorVersion"));

        // The former address of this information is gone.
        assertEquals(HttpStatus.NOT_FOUND, get("/info").getStatusCode());
    }

    @Test
    void requestId_isEchoedOrGenerated() throws Exception {
        var echoed = toResponseEntity(client.post()
                .uri("/$validate")
                .contentType(MediaType.parseMediaType("application/fhir+json"))
                .header("X-Request-Id", "client-id-42")
                .body(loadPatient())
                .exchange()
                .returnResult(String.class));
        assertEquals("client-id-42", echoed.getHeaders().getFirst("X-Request-Id"));

        var generated = post("/$validate", loadPatient()).getHeaders().getFirst("X-Request-Id");
        assertTrue(generated != null && generated.length() == 36, "expected a generated UUID, got: " + generated);

        var replaced = toResponseEntity(client.get()
                .uri("/metadata")
                .header("X-Request-Id", "not acceptable <id>")
                .exchange()
                .returnResult(String.class));
        assertFalse("not acceptable <id>".equals(replaced.getHeaders().getFirst("X-Request-Id")));
    }

    private static final String INVALID_PATIENT = """
            { "resourceType": "Patient", "gender": "no-such-gender", "birthDate": "not-a-date" }
            """;

    @Test
    void language_changesTheMessagesOfThatRequestOnly() throws Exception {
        var body = INVALID_PATIENT.getBytes(StandardCharsets.UTF_8);
        var before = post("/$validate", body).getBody();
        var german = post("/$validate?language=de", body).getBody();
        var after = post("/$validate", body).getBody();

        assertFalse(before.equals(german), "expected translated messages with language=de, got: " + german);
        assertEquals(before, after, "the language of one request must not leak into the next one");

        var parameters = """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "resource", "resource": %s },
                    { "name": "language", "valueCode": "de" }
                  ]
                }
                """.formatted(INVALID_PATIENT);
        var fromBody =
                post("/$validate", parameters.getBytes(StandardCharsets.UTF_8)).getBody();
        // The positions differ (the wrapped resource is written out again), the messages do not.
        assertEquals(
                issueTexts(german),
                issueTexts(fromBody),
                "language in a Parameters body must work like the query parameter");
    }

    private static List<String> issueTexts(String outcome) throws Exception {
        var texts = new java.util.ArrayList<String>();
        for (var issue : MAPPER.readTree(outcome).get("issue")) {
            texts.add(issue.path("severity").asText() + " "
                    + issue.path("details").path("text").asText());
        }
        return texts;
    }

    @Test
    void language_invalidTag_returns400() throws Exception {
        var response = post("/$validate?language=not_a_language!", loadPatient());
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertTrue(errorDiagnostics(response).contains("language"));
    }

    private static final String PATIENT_WITH_NARRATIVE = """
            { "resourceType": "Patient", "id": "n1",
              "text": { "status": "generated",
                        "div": "<div xmlns=\\"http://www.w3.org/1999/xhtml\\"><script>x</script></div>" },
              "gender": "female" }
            """;

    /// By default the narrative is taken out: its XHTML is not checked, and the validator is not
    /// allowed to complain (dom-6) that a resource which has a narrative has none.
    @Test
    void stripNarrative_default_skipsTheNarrativeWithoutDom6() throws Exception {
        var body = PATIENT_WITH_NARRATIVE.getBytes(StandardCharsets.UTF_8);

        var stripped = post("/$validate", body).getBody();
        assertFalse(stripped.contains("dom-6"), "dom-6 reported for a resource with a narrative: " + stripped);
        assertFalse(stripped.contains("script"), "the narrative must not be validated: " + stripped);
        assertEquals(stripped, post("/$validate?strip-narrative=true", body).getBody());

        // A resource that really has no narrative still gets the best practice warning.
        var none = post(
                        "/$validate",
                        "{ \"resourceType\": \"Patient\", \"gender\": \"female\" }".getBytes(StandardCharsets.UTF_8))
                .getBody();
        assertTrue(none.contains("dom-6"), "expected dom-6 for a resource without a narrative: " + none);
    }

    @Test
    void stripNarrative_false_validatesTheNarrative() throws Exception {
        var body = PATIENT_WITH_NARRATIVE.getBytes(StandardCharsets.UTF_8);

        var validated = post("/$validate?strip-narrative=false", body).getBody();
        assertTrue(validated.contains("script"), "expected the XHTML of the narrative to be checked: " + validated);
        assertFalse(validated.contains("dom-6"), validated);

        var parameters = """
                {
                  "resourceType": "Parameters",
                  "parameter": [
                    { "name": "resource", "resource": %s },
                    { "name": "strip-narrative", "valueBoolean": false }
                  ]
                }
                """.formatted(PATIENT_WITH_NARRATIVE);
        var fromBody =
                post("/$validate", parameters.getBytes(StandardCharsets.UTF_8)).getBody();
        assertTrue(fromBody.contains("script"), "strip-narrative in a Parameters body must work: " + fromBody);
    }

    @Test
    void stripNarrative_appliesToEveryBundleEntry() throws Exception {
        var bundle = """
                { "resourceType": "Bundle", "type": "batch",
                  "entry": [ { "fullUrl": "urn:uuid:5f1c2a0e-0000-4000-8000-000000000001", "resource": %s } ] }
                """.formatted(PATIENT_WITH_NARRATIVE).getBytes(StandardCharsets.UTF_8);

        var stripped = post("/$validate-bundle", bundle).getBody();
        assertFalse(stripped.contains("dom-6"), stripped);
        assertFalse(stripped.contains("script"), stripped);
        var validated = post("/$validate-bundle?strip-narrative=false", bundle).getBody();
        assertTrue(validated.contains("script"), validated);
    }

    @Test
    void stripNarrative_invalidValue_returns400() throws Exception {
        var response = post("/$validate?strip-narrative=maybe", loadPatient());
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertTrue(errorDiagnostics(response).contains("strip-narrative"));
    }

    /// The web page and everything it loads come from the service itself.
    @Test
    void webPage_isServedWithAllItsAssets() throws Exception {
        var page = get("/");
        assertEquals(HttpStatus.OK, page.getStatusCode());
        var html = page.getBody();
        assertTrue(html.contains("<title>FHIR Validator</title>"), html);

        // Nothing is loaded from another host: no CDN, and a policy that forbids it.
        assertFalse(
                java.util.regex.Pattern.compile("<(script|link|img)\\b[^>]*\\b(src|href)=\"(https?:)?//")
                        .matcher(html)
                        .find(),
                "the page must not load anything from another host");
        assertTrue(html.contains("default-src 'self'"), "expected a Content-Security-Policy");

        var assets = java.util.regex.Pattern.compile("\\b(?:src|href)=\"(assets/[^\"]+)\"")
                .matcher(html);
        int count = 0;
        while (assets.find()) {
            var asset = get("/" + assets.group(1));
            assertEquals(HttpStatus.OK, asset.getStatusCode(), assets.group(1));
            assertFalse(asset.getBody().isBlank(), assets.group(1));
            count++;
        }
        assertTrue(count >= 6, "expected the styles, the scripts and the licenses, found " + count);
    }

    /// Issues say where they are in the JSON that was sent: the page uses it to show them in the
    /// editor.
    @Test
    void validate_reportsLineAndColumnOfAnIssue() throws Exception {
        var body = "{\n  \"resourceType\": \"Patient\",\n  \"birthDate\": \"1980-13-01\"\n}\n";

        var outcome = MAPPER.readTree(
                post("/$validate", body.getBytes(StandardCharsets.UTF_8)).getBody());

        JsonNode date = null;
        for (var issue : outcome.get("issue")) {
            if (issue.path("expression").toString().contains("Patient.birthDate")) date = issue;
        }
        assertTrue(date != null, "expected an issue for Patient.birthDate: " + outcome);
        int line = 0;
        String messageId = null;
        for (var extension : date.path("extension")) {
            var url = extension.get("url").asText();
            if (url.endsWith("/operationoutcome-issue-line")) {
                line = extension.get("valueInteger").asInt();
            }
            if (url.endsWith("/operationoutcome-message-id")) {
                messageId = extension.get("valueCode").asText();
            }
        }
        assertEquals(3, line, "the issue is on the third line of the request: " + date);
        assertTrue(messageId != null && !messageId.isBlank(), "expected the message id: " + date);
    }

    private static String operationDefinition(JsonNode node, String operationName) {
        for (var op : node.get("operation")) {
            if (operationName.equals(op.get("name").asText())) {
                return op.get("definition").asText();
            }
        }
        throw new AssertionError("operation '" + operationName + "' not declared");
    }
}
