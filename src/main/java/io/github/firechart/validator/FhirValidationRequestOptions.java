package io.github.firechart.validator;

import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.hl7.fhir.validation.service.utils.ValidationLevel;

@Getter
@Setter
public class FhirValidationRequestOptions {
    boolean disableTerminology;
    ValidationLevel validationLevel;
    List<String> profileList = new ArrayList<>();
    /// The {@code mode} operation input parameter (create | update | delete), when the request
    /// body was a {@code Parameters} resource carrying one. Accepted for spec compliance but not
    /// currently acted on: this service has no resource store, so create/update/delete-specific
    /// validation semantics (e.g. checking id conflicts) don't apply.
    String mode;
}
