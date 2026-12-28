package io.github.firechart.validator.test;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.firechart.validator.FhirValidationRequestOptions;
import io.github.firechart.validator.FhirValidator;
import io.github.firechart.validator.FhirValidatorConfiguration;
import io.github.firechart.validator.ValidationEnginePool;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/// The setting {@code validator.allow-example-urls}. Checked on every engine of the pool, as all
/// but the first are copies that have to keep it. No implementation guides are needed for that.
class AllowExampleUrlsIT {

    private static final byte[] PATIENT = """
            {
              "resourceType": "Patient",
              "identifier": [ { "system": "http://example.org/patients", "value": "1" } ]
            }
            """.getBytes(StandardCharsets.UTF_8);

    private static void assertExampleUrlErrors(
            int expected, ValidationEnginePool pool, FhirValidatorConfiguration configuration) throws Exception {
        assertEquals(2, pool.engines().size());
        for (var engine : pool.engines()) {
            var validator = new FhirValidator(new ValidationEnginePool(List.of(engine)));
            var result = validator.validateBytes(PATIENT, configuration, new FhirValidationRequestOptions());
            int errors = 0;
            for (var issue :
                    new ObjectMapper().readTree(result.getResourceBytes()).get("issue")) {
                if ("error".equals(issue.get("severity").asText())
                        && issue.toString().contains("Example URLs are not allowed")) {
                    errors++;
                }
            }
            assertEquals(expected, errors, new String(result.getResourceBytes(), StandardCharsets.UTF_8));
        }
    }

    @Nested
    @SpringBootTest(properties = {"validator.poolSize=2", "validator.ig="})
    class ByDefault {
        @Autowired
        ValidationEnginePool pool;

        @Autowired
        FhirValidatorConfiguration configuration;

        @Test
        void exampleUrlsAreAccepted() throws Exception {
            assertExampleUrlErrors(0, pool, configuration);
        }
    }

    @Nested
    @SpringBootTest(properties = {"validator.poolSize=2", "validator.ig=", "validator.allow-example-urls=false"})
    class TurnedOff {
        @Autowired
        ValidationEnginePool pool;

        @Autowired
        FhirValidatorConfiguration configuration;

        @Test
        void exampleUrlsAreErrors() throws Exception {
            assertExampleUrlErrors(1, pool, configuration);
        }
    }
}
