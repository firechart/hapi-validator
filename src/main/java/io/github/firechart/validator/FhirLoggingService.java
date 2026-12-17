package io.github.firechart.validator;

import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.utilities.logging.ILoggingService;
import org.slf4j.Logger;

// https://hapifhir.io/hapi-fhir/docs/appendix/logging.html
@Slf4j
public class FhirLoggingService implements ILoggingService {
    public static Logger getLog() {
        return log;
    }

    @Override
    public void logMessage(String s) {
        log.info(s);
    }

    @Override
    public void logDebugMessage(LogCategory logCategory, String s) {
        log.debug(s);
    }
}
