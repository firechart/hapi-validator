package io.github.firechart.validator;

import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.hl7.fhir.utilities.validation.ValidationMessage;

@Getter
public class FhirValidationResult {

    @Getter
    @Setter
    byte[] resourceBytes;

    @Getter
    @Setter
    List<ValidationMessage> messages = new ArrayList<>();

    public FhirValidationResult() {}
}
