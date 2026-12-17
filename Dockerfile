# Runtime image for the validator service. Expects the application JAR to be built first:
#   ./mvnw package        (or `verify`, as in CI)
#   docker build -t validator-service .
FROM eclipse-temurin:25-jre-noble

# Run as an unprivileged user. Its home directory holds the FHIR package cache (~/.fhir),
# which the validator fills on startup; mount a volume there to keep it between restarts.
RUN useradd --system --create-home --uid 10001 validator
USER validator
WORKDIR /app

COPY target/validator-service-*.jar /app/validator-service.jar

EXPOSE 8080
# JVM options (e.g. -Xmx, proxy, truststore) can be passed via JAVA_TOOL_OPTIONS,
# Spring settings via environment variables or a mounted application.yaml (see README).
ENTRYPOINT ["java", "-jar", "/app/validator-service.jar"]
