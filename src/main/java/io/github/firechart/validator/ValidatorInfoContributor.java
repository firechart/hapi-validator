package io.github.firechart.validator;

import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.stereotype.Component;

/// What {@code GET /actuator/info} says about this instance, under {@code validator}: the versions
/// of the application and of the validator library, the FHIR version, the configured packages,
/// the terminology server and the size of the engine pool.
@Component
public class ValidatorInfoContributor implements InfoContributor {

    private final FhirValidatorConfiguration configuration;
    private final ValidationEnginePool enginePool;

    public ValidatorInfoContributor(FhirValidatorConfiguration configuration, ValidationEnginePool enginePool) {
        this.configuration = configuration;
        this.enginePool = enginePool;
    }

    @Override
    public void contribute(Info.Builder builder) {
        builder.withDetail("validator", new ApplicationProperties.ApplicationInfo(configuration, enginePool.size()));
    }
}
