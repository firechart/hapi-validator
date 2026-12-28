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
     * Whether the narrative (the top-level 'text') of a resource is taken out before validation, so
     * that the validator does not spend time on its XHTML. The complaint that a resource has no
     * narrative (dom-6) is then left out for the resources that had one. A request can override it
     * with its 'strip-narrative' parameter. Default: true.
     */
    Boolean stripNarrative = true;

    /**
     * Default language tag (e.g. 'de', 'de-DE') of the validation messages and of the display names
     * checked in terminology validation; a request can override it with its 'language' parameter.
     * Display names need the terminology server to have that language for the code systems in question.
     * If not set, English.
     */
    String language;

    /**
     * SNOMED CT edition used in terminology validation: an edition code (e.g. '731000124108') or one
     * of the aliases of the HL7 validator (e.g. 'intl', 'us'). If not set, the international edition.
     */
    String sct;

    /**
     * Whether a code from a code system that is unknown to the validator and to the terminology
     * server is an error (true) or a warning (false).
     */
    Boolean unknownCodeSystemsCauseErrors = false;

    /**
     * Whether example URLs (example.org, acme.com, ...) are accepted in a resource. When false, they
     * are errors, as in the HL7 validator by default. Default: true.
     */
    Boolean allowExampleUrls = true;

    public String getSv() {
        if (sv == null || sv.isBlank()) return "4.0.1";
        return sv;
    }

    public void setSv(String value) {
        sv = value;
    }

    Integer poolSize;

    /**
     * The most engines that one $validate-bundle request may use at the same time. Engines beyond the
     * first are taken only while they are free and given back as soon as another request waits.
     * If not set, the pool size; 1 validates the entries of a bundle one after another.
     */
    Integer bundleParallelism;

    /**
     * How many requests may wait for a free engine. Further requests are rejected with 503.
     * If not set, 8 per engine.
     */
    Integer queueSize;

    /**
     * How long a request may wait for a free engine before it is rejected with 503.
     */
    java.time.Duration acquireTimeout = ValidationEnginePool.DEFAULT_ACQUIRE_TIMEOUT;

    /**
     * When true (the default), only the first engine loads the packages; the others are copies of it
     * (see the ValidationEngine copy constructor) that share its loaded resources. When false, every
     * engine loads the packages itself: slower to start, about as much memory per engine as the first.
     */
    Boolean cloneEngines = true;

    /**
     * Whether any server certificate is accepted in HTTPS connections (package registries,
     * terminology server). Insecure: only for testing against servers with self-signed
     * certificates. Default: false.
     */
    Boolean trustAllCertificates = false;

    /**
     * Whether the host name of an HTTPS server is not checked against its certificate. Insecure:
     * only for testing. Default: false.
     */
    Boolean disableHostnameVerifier = false;
}
