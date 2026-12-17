package io.github.firechart.validator;

import java.io.InputStream;
import java.util.List;
import java.util.Properties;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class ApplicationProperties {
    /// The version of the application:
    ///  - from the manifest of the JAR ({@code Implementation-Version}) when running a packaged JAR.
    ///    The build writes it at packaging time, with the version worked out from git;
    ///  - otherwise from {@code META-INF/build-info.properties} (the {@code build-info} goal of
    ///    {@code spring-boot-maven-plugin}, see pom.xml) - when running from a directory of classes,
    ///    as IDEs and tests do. An IDE may write that file itself, with the placeholder version of
    ///    pom.xml, which is why the manifest comes first;
    ///  - "Unknown" when neither is there.
    public static String getAppVersion() {
        Package pkg = ApplicationProperties.class.getPackage();
        String manifestVersion = (pkg != null) ? pkg.getImplementationVersion() : null;
        if (manifestVersion != null && !manifestVersion.isBlank()) {
            return manifestVersion;
        }
        try (InputStream in = ApplicationProperties.class.getResourceAsStream("/META-INF/build-info.properties")) {
            if (in != null) {
                var props = new Properties();
                props.load(in);
                var version = props.getProperty("build.version");
                if (version != null && !version.isBlank()) {
                    return version;
                }
            }
        } catch (Exception e) {
            log.error("Failed to read the build information", e);
        }
        return "Unknown";
    }

    public static String getHapiValidatorVersion() {
        return org.hl7.fhir.utilities.VersionUtil.getVersion();
    }

    public static class ApplicationInfo {
        public String appVersion;
        public String hapiValidatorVersion;
        public String fhirVersion;
        public List<String> implementationGuides;
        public String terminologyServer;
        public int poolSize;

        public ApplicationInfo(FhirValidatorConfiguration configuration, int poolSize) {
            this.poolSize = poolSize;
            appVersion = getAppVersion();
            hapiValidatorVersion = getHapiValidatorVersion();
            fhirVersion = configuration.getSv();
            implementationGuides = configuration.ig;
            terminologyServer = configuration.txServer;
        }
    }
}
