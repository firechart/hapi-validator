# FHIR Validator Service

A lightweight, high-performance HTTP service wrapping the official HL7/HAPI FHIR Validator (FHIR R4).
It is built into a single Spring Boot JAR that you can drop into your infrastructure.

Unlike the official FHIR Validator Wrapper, this project is optimized for speed and reliability in
persistent runtime environments. FHIR packages are loaded once at startup into a pool of
memory-resident validation engines, so requests never pay the cost of loading packages from disk.

## Contents

- [Requirements](#requirements)
- [Quick start](#quick-start)
- [Configuration](#configuration)
- [Fetching FHIR packages (proxy and truststore)](#fetching-fhir-packages-proxy-and-truststore)
- [HTTP endpoints](#http-endpoints)
- [Docker and deployment](#docker-and-deployment)
- [Performance testing](#performance-testing)
- [License](#license)

## Requirements

- JDK 25 (see `java.version` in `pom.xml`)
- Network access to FHIR package registries, or a proxy and truststore (see below)
- Memory: every validation engine holds all configured IGs in memory, so size the heap to
  `poolSize` × IG footprint (for example `-Xmx6g` for 8 engines)

## Quick start

```bash
./mvnw clean package
java -jar target/validator-service-<version>.jar
```

The server listens on port 8080 by default. Startup can take several minutes because the packages are
fetched or loaded and every engine in the pool is initialized. Then:

```bash
curl -X POST "http://localhost:8080/Patient/\$validate" \
     -H "Content-Type: application/fhir+json" \
     -d @patient.json
```

## Configuration

Settings come from `application.yaml` or from command-line arguments. The defaults are in
`src/main/resources/application.yaml`.

### Properties

| Property                  | Description                                                                          |
|---------------------------|--------------------------------------------------------------------------------------|
| `server.port`             | HTTP port (default `8080`)                                                           |
| `validator.sv`            | FHIR version, e.g. `'4.0.1'`                                                         |
| `validator.ig`            | List of FHIR packages (`name#version`) to load                                       |
| `validator.tx-server`     | Terminology server URL. Leave empty to disable terminology validation entirely      |
| `validator.tx-log`        | Optional path of the terminology server log file                                     |
| `validator.locale`        | Locale of validation messages (default `en`)                                         |
| `validator.remove-text`   | Strip the narrative (`text`) from resources before validation                        |
| `validator.poolSize`      | Number of validation engines. Defaults to the number of vCPUs                        |
| `otel.*`                  | OpenTelemetry export (metrics and logs only, traces are disabled)                    |

Example `application.yaml`:

```yaml
server:
  port: 3500

validator:
  sv: '4.0.1'
  ig:
    - 'de.medizininformatikinitiative.kerndatensatz.base#2026.0.0'
    - 'hl7.fhir.us.core#6.1.0'
  tx-server: 'https://terminology.example.org/fhir'
  poolSize: 4
```

The same settings as command-line arguments:

```bash
java -jar validator-service.jar \
     --server.port=3500 \
     --validator.sv=4.0.1 \
     --validator.tx-server= \
     --validator.poolSize=4 \
     --validator.ig[0]=hl7.fhir.us.core#6.1.0
```

### Externalizing application.yaml

Copy the example `application.yaml` next to the JAR (or into `./config/`). Spring Boot picks up
`./application.yaml` and `./config/application.yaml` automatically. To use another location:

```bash
java -jar validator-service.jar --spring.config.location=file:C:/path/to/application.yaml
```

The same property can be passed as a JVM option (`-Dspring.config.location=...`) or as the
`SPRING_CONFIG_LOCATION` environment variable.

- `spring.config.location` **replaces** the default locations. Use `spring.config.additional-location`
  to add a file that overrides the defaults while keeping them.
- A path ending with `/` is treated as a directory (`file:./config/`).
- Prefix with `optional:` (`optional:file:...`) if the file may be missing, otherwise startup fails.

## Fetching FHIR packages (proxy and truststore)

The application automatically downloads the packages listed in `validator.ig` from well-known FHIR
package registries, including from restricted networks. For that you need to:

1. **Configure the proxy and a truststore** (JKS or PKCS12):

   ```bash
   java -Dhttp.proxyHost=<proxy_host> \
        -Dhttp.proxyPort=3128 \
        -Dhttps.proxyHost=<proxy_host> \
        -Dhttps.proxyPort=3128 \
        -Dhttp.nonProxyHosts=*.domain.com \
        -Djavax.net.ssl.trustStore=/path/to/truststore.jks \
        -jar validator-service.jar
   ```

   Add `-Dhttps.proxyUser=...` and `-Dhttps.proxyPassword=...` if the proxy requires authentication.

   - **Production VMs:** the proxy host is usually the host VM IP, port 3128, no credentials. Use
     the same settings for containerized applications.
   - **Dev workstations:** proxy settings are managed by Windows (stored in the registry) and
     require credentials, e.g. `proxy_host:8080`.
   - **IntelliJ IDEA:** use macro variables for absolute paths, e.g.
     `-Djavax.net.ssl.trustStore=$ProjectFileDir$/tools/truststore.jks`.

2. **Make sure the truststore contains valid certificates** for:
   - https://packages.fhir.org/
   - https://packages2.fhir.org/
   - https://simplifier.net
   - your terminology server(s)

   The `tools/jks.ps1` PowerShell script builds a truststore from a list of URLs. See
   [`tools/README.md`](tools/README.md) for setup (`.env`, proxy credentials) and usage.

On startup the log shows the packages being fetched. If the application reports `fetch failed` and
exits, download the problematic packages manually and make them available to the application.

## HTTP endpoints

All validation endpoints accept `application/json`, `text/json` or `application/fhir+json` and return an
`OperationOutcome` (or a Bundle for `$validate-bundle`). The request body may be a bare resource or a
`Parameters` resource wrapping `resource` (required), `mode` and `profile`.

| Method | Path                           | Description                                                                                                                                    |
|--------|--------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------|
| `POST` | `/{resourceType}/$validate`    | Standard FHIR `$validate` (type level). Returns 400 if the body's `resourceType` differs from the URL.                                         |
| `POST` | `/{resourceType}/{id}/$validate` | Standard FHIR `$validate` (instance level). A body is always required, since the service has no resource store.                              |
| `POST` | `/$validate`                   | Non-standard system-level shortcut: validates a single resource of any type.                                                                   |
| `POST` | `/validateResource`            | Same as `/$validate`. This is the contract of the Blaze [external validator](https://blaze-server.org/validation/external-validator.html): set Blaze's `EXTERN_VALIDATOR_URL` to this server's base URL. |
| `POST` | `/$validate-bundle`            | Non-standard: validates every entry of a batch Bundle and returns a batch-response Bundle with an `OperationOutcome` per entry.                |
| `GET`  | `/`                            | HTML home page with information about the deployed validator.                                                                                  |
| `GET`  | `/info`                        | Application configuration and environment information (JSON).                                                                                  |
| `GET`  | `/metadata`                    | Server metadata (JSON).                                                                                                                        |
| `GET`  | `/swagger-ui/index.html`       | Swagger API documentation.                                                                                                                     |

Optional query parameters:

| Parameter | Applies to              | Description                                                                                          |
|-----------|-------------------------|------------------------------------------------------------------------------------------------------|
| `profile` | all single-resource ops | A single profile URL to validate against                                                             |
| `tx`      | all validation ops      | `false` or `0` disables terminology validation for this request. Always off if no `tx-server` is set |
| `level`   | all validation ops      | Minimum issue level to report: `info`, `warning`/`warnings`, `error`/`errors`. Default: all issues   |

## Docker and deployment

CI is restricted in our environment, so integration tests are currently launched manually.

Build the application as a JAR and attach it to any Java-based container image (Eclipse Temurin,
OpenJDK, Alpine JDK). Mount the environment-specific artifacts as volumes:

- `application.yaml`: see [Externalizing application.yaml](#externalizing-applicationyaml)
- the truststore file (`.jks`)

and pass the proxy and truststore JVM options described [above](#fetching-fhir-packages-proxy-and-truststore).

## Performance testing

`stress/`: .NET console app that reads test data from an InterSystems IRIS database
for load testing.

## License

This project is licensed under the **Apache License 2.0**. See [LICENSE](LICENSE).
