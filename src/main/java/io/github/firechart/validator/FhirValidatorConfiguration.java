package io.github.firechart.validator;

import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties("validator")
@Getter
@Setter
public class FhirValidatorConfiguration {

    /**
     * The FHIR version to use for validation. This is a mandatory field.
     * getSv()/setSv() below are hand-written (not Lombok-generated): getSv() falls back to a
     * default when unset, so it can't be a plain field accessor.
     */
    String sv;
    /**
     * The IGs to load for validation. This is an optional field.
     */
    List<String> ig = new ArrayList<>();
    /**
     * The terminology server URL to use for validation. This is an optional field.
     */
    String txServer;
    /**
     * The terminology server log file to use for validation. This is an optional field.
     */
    String txLog;
    /**
     * The terminology cache
     */
    String txCache;
    /**
     * Removes OperationOutcome text from the validation result. This is an optional field.
     */
    Boolean removeText = false;

    /**
     * Language tag for display name validation sent to the terminology server (e.g. 'de', 'de-DE').
     * Requires the terminology server to have the requested language loaded for relevant code systems.
     * If not set, defaults to en-US.
     */
    String language;

    public String getSv() {
        if (sv == null || sv.isBlank()) return "4.0.1";
        return sv;
    }

    public void setSv(String value) {
        sv = value;
    }

    Integer poolSize;
}
