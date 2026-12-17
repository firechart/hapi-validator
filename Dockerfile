# Runtime image for the validator service. Expects the application JAR to be built first:
#   ./mvnw package        (or `verify`, as in CI)
#   docker build -t validator-service .
FROM eclipse-temurin:25-jre-noble

# Run as an unprivileged user. The directories below are the mount points for volumes (see
# README, section Docker); they exist in the image and belong to that user, so that a named
# volume mounted there is writable for it:
#   /home/validator/.fhir/packages   FHIR package cache, filled on startup
#   /data/tx-cache                   terminology cache   (validator.tx-cache)
#   /data/tx-log                     terminology log     (validator.tx-log)
RUN useradd --system --create-home --uid 10001 validator \
    && mkdir -p /home/validator/.fhir/packages /data/tx-cache /data/tx-log \
    && chown -R validator:validator /home/validator/.fhir /data
USER validator
WORKDIR /app

COPY target/validator-service-*.jar /app/validator-service.jar

EXPOSE 8080
# JVM options (e.g. -Xmx, proxy, truststore) can be passed via JAVA_TOOL_OPTIONS,
# Spring settings via environment variables or a mounted application.yaml (see README).
# -XX:-DontCompileHugeMethods lets the JIT compile the validator's largest methods, which the JVM
# otherwise leaves to the interpreter; see benchmark/RESULTS.md.
ENTRYPOINT ["java", "-XX:-DontCompileHugeMethods", "-jar", "/app/validator-service.jar"]
