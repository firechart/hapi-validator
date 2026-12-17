package io.github.firechart.validator;

import java.nio.charset.StandardCharsets;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class FhirEntryLax {
    // FHIR Bundle entry resource as a string encoded as UTF-8 byte array
    byte[] resourceByteArray;

    // The resourceType of that resource, null if it has none
    String resourceType;

    // Whether the resource had a narrative that was taken out
    boolean narrativeStripped;

    // Entry full URL, if any
    String fullUrl;

    // FHIR Bundle entry resource as String
    public String getResourceJson() {
        if (resourceByteArray == null) return null;
        return new String(resourceByteArray, StandardCharsets.UTF_8);
    }
}
