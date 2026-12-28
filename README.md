# FHIR Validator Service

A scalable HTTP service for validating FHIR R4 resources against implementation guides.

Validation is done by the HL7 FHIR core library (`org.hl7.fhir.validation`, published by the
HAPI FHIR project) - the same engine that powers the official HL7 FHIR Validator
(`validator_cli.jar`). This project adds a long-running Spring Boot service around that
engine, built for throughput.

## Contents

- [How it works](#how-it-works)
- [Performance](#performance)
- [Requirements](#requirements)
- [Quick start](#quick-start)
- [Operations](#operations)
- [Configuration](#configuration)
- [Fetching FHIR packages (proxy and truststore)](#fetching-fhir-packages-proxy-and-truststore)
- [Health and info](#health-and-info)
- [Observability](#observability)
- [Docker](#docker-1)
- [Recommendations](#recommendations)
- [Development](#development)
- [Performance testing](#performance-testing)
- [License](#license)

## How it works

Loading implementation guides is the expensive part of validation: it takes tens of seconds
and hundreds of megabytes. The command-line validator pays that price on every run. This
service pays it once, at startup, and then keeps the loaded packages in memory.

A single validation engine does not make good use of several CPU cores, because concurrent
requests contend for the locks inside its context. The service therefore keeps a **pool of
validation engines**:

- at startup it creates `validator.poolSize` engines with the packages from `validator.ig`
  and all their dependencies, generates the snapshots and pre-parses the FHIRPath invariants,
  so that no request pays for a cold start;
- every request takes a free engine from the pool, validates with it and gives it back.
  Per-request settings (profile, terminology on/off, issue level) apply to that request only;
- when all engines are busy, further requests wait for a free one. The pool size is thus the
  number of validations that run at the same time;
- the wait is bounded. At most `validator.queueSize` requests wait, each no longer than
  `validator.acquireTimeout`; beyond that the service answers `503 Service Unavailable` with a
  `Retry-After` header and an `OperationOutcome`, before it reads the request body.

```mermaid
flowchart TB
    client(["Client"])
    registry["FHIR package registries"]
    packages[("FHIR package cache<br/>~/.fhir/packages")]
    queue["Wait for a free engine"]

    subgraph pool["Engine pool: validator.poolSize = CPU cores by default"]
        direction LR
        e1["Engine 1"] ~~~ e2["Engine 2"] ~~~ e3["..."] ~~~ en["Engine N"]
    end

    defs[("Loaded packages, in memory,<br/>shared by all engines")]
    txcache[("Terminology cache")]
    tx["Terminology server<br/>(optional)"]

    client <-- "$validate<br/>$validate-bundle" --> queue
    queue -- "takes a free engine" --> pool
    pool -- "validates against" --- defs
    pool -. "checks codes" .-> txcache
    txcache -. "$validate-code" .-> tx
    registry -. "at startup" .-> packages
    packages -. "at startup" .-> defs
```

Solid lines are the path of every request: it waits for a free engine, is validated by one
engine against the packages in memory, and the answer goes back to the client. Dotted lines are
what happens only sometimes. At startup the packages missing from the package cache are
downloaded from the registries and loaded into memory. With a terminology server configured, an
engine checks codes against the terminology cache and asks the server only for what the cache
does not have.

By default only the first engine loads the packages. The others are copies of it that share the
loaded definitions, so a larger pool costs little memory and startup time
(`validator.cloneEngines`).

The entries of a bundle sent to `$validate-bundle` are validated independently of each other,
so a large bundle is spread over the engines that are free at that moment (one more engine per
50 entries, at most `validator.bundleParallelism`). The additional engines are given back as
soon as another request waits, so under load every bundle uses one engine.

## Performance

Resources validated per second, by pool size, when the same resources are sent one by one
(`POST /$validate`, with as many clients as engines and with twice as many) and all in one
bundle (`POST /$validate-bundle`, with one client and with as many clients as engines). N is the
pool size:

| Pool size | One by one, N clients | One by one, 2N clients | In a bundle, 1 client | In a bundle, N clients |
|----------:|----------------------:|-----------------------:|----------------------:|-----------------------:|
| 1         | 217                   | 342                    | 460                   | -                      |
| 4         | 684                   | 899                    | 1220                  | 1360                   |
| 8         | 1177 / 1194           | 1309 / 1316            | 1140 / 1150           | 1900 / 1770            |
| 12        | 1408                  | 1440                   | 1060                  | 1840                   |

One resource sent alone takes 3.3-3.7 ms (p50), a bundle of 230 resources sent alone 0.2 s on 4
or more engines. Where a cell has two values, that configuration was run twice.

- Service: version 0.2.0 as the released Docker image, `-Xmx4g`, the default packages (IPS 2.0.1
  and US Core 9.0.0), no terminology server.
- Resources: the 230 example resources of US Core, 14.7 KB on average; clients send without
  think time.
- Machine: a workstation with an Intel Core i7-12700 (8 performance and 4 efficiency cores, 20
  threads), 32 GB RAM, Windows 11, power scheme "High performance". Docker Desktop (WSL 2) with
  20 CPUs and 16 GB.
  The load generator ran on the same machine. Measured on 2026-12-18.

The power settings of the machine matter: with the default power scheme of this workstation
("HP Optimized") the same image was about 3 times slower. [benchmark/RESULTS.md](benchmark/RESULTS.md)
has the latencies, startup time, memory and the observations.

## Requirements

- JDK 25 to build and run.
- Network access to the FHIR package registries, or a proxy and a truststore (see
  [below](#fetching-fhir-packages-proxy-and-truststore)), unless the packages are already in the
  local package cache (`~/.fhir/packages`).
- Memory: with the default packages (IPS and US Core) about 1 GB of heap for a pool of up to 12
  engines, plus the requests in flight; `-Xmx4g` is a comfortable start.

## Quick start

### Docker

The released images are published as `ghcr.io/firechart/hapi-validator`:

```bash
docker run -p 8080:8080 ghcr.io/firechart/hapi-validator:0.2.0
```

Without a tag (`ghcr.io/firechart/hapi-validator`) Docker takes the latest release. For the
configuration, the volumes and the health probes of a container see [Docker](#docker-1).

### Docker Compose

[docker-compose.yaml](docker-compose.yaml) runs the same released image, with volumes for the
downloaded FHIR packages and the terminology cache, and a health check. It builds nothing: the
file alone is enough.

```bash
curl -O https://raw.githubusercontent.com/firechart/hapi-validator/main/docker-compose.yaml
docker compose up -d
docker compose logs -f      # follow the startup
```

The service is ready when `docker compose ps` shows it as `healthy`. Settings are environment
variables in that file. It starts 2 validation engines (`VALIDATOR_POOLSIZE`; comment the line
out to use all CPU cores), and its commented lines show the other usual settings (packages,
terminology server). `VALIDATOR_PORT=9090 docker compose up -d` publishes another port, and
`VALIDATOR_VERSION=0.2.0` pins a release instead of the latest one.

### Java command line

With JDK 25 (see [Requirements](#requirements)), build the service and start the JAR:

```bash
./mvnw clean package
java -XX:-DontCompileHugeMethods -jar target/validator-service-<version>.jar
```

### First request

The service listens on port 8080. Startup takes from half a minute to several minutes: the
packages are downloaded on the first run and loaded into the first engine (about 30 s with the
default packages). Then:

```bash
curl -X POST 'http://localhost:8080/$validate' \
     -H 'Content-Type: application/fhir+json' \
     -d @patient.json
```

The response is an `OperationOutcome` with the issues found.

## Operations

The service is not a FHIR server: it stores nothing, and offers only validation. It publishes a
`CapabilityStatement` at `/metadata` and describes its operations with its own
`OperationDefinition` resources, because they differ from the standard
[`$validate`](https://hl7.org/fhir/R4/resource-operation-validate.html): they also work at the
system level, always need the resource in the request body, and take extra parameters.

| Method | Path                             | Description                                                                                  |
|--------|----------------------------------|----------------------------------------------------------------------------------------------|
| `POST` | `/$validate`                     | Validates one resource of any type.                                                          |
| `POST` | `/{resourceType}/$validate`      | The same at the type level; 400 if the type of the resource differs from the URL.            |
| `POST` | `/{resourceType}/{id}/$validate` | The same at the instance level. The body is still required.                                  |
| `POST` | `/$validate-bundle`              | Validates every entry of a Bundle on its own; returns a `batch-response` Bundle with an `OperationOutcome` and a status (`200` or `400`) per entry. |
| `POST` | `/validateResource`              | Same as `/$validate`, for the Blaze [external validator](https://blaze-server.org/validation/external-validator.html) contract: set `EXTERN_VALIDATOR_URL` of Blaze to the base URL of this service. |
| `GET`  | `/metadata`                      | `CapabilityStatement`: the operations, the resource types and the loaded implementation guides. |
| `GET`  | `/OperationDefinition/{id}`      | Definition of an operation: `validate` or `validate-bundle`.                                 |
| `GET`  | `/actuator/health`               | Health of the service; `/actuator/health/liveness` and `/actuator/health/readiness` are the probes for an orchestrator. See [Health and info](#health-and-info). |
| `GET`  | `/actuator/info`                 | What this instance is: versions, packages, terminology server, pool size (JSON).             |
| `GET`  | `/`                              | Web page: validate a resource in the browser. See [Web page](#web-page).                    |
| `GET`  | `/swagger-ui/index.html`         | Swagger UI.                                                                                  |

Request and response bodies are JSON (`application/fhir+json`, `application/json` or
`text/json`). The body is either the resource itself or a `Parameters` resource with the
parameters below. Errors, such as a malformed body, are returned as an `OperationOutcome` too.

| Parameter  | In                | Description                                                                              |
|------------|-------------------|------------------------------------------------------------------------------------------|
| `resource` | body              | The resource to validate (the Bundle for `$validate-bundle`). Required.                  |
| `profile`  | query or body     | Canonical URL of a profile to validate against, in addition to `meta.profile`.           |
| `tx`       | query or body     | `false` turns terminology validation off for this request. Default: on. Without a terminology server the codes are checked against the code systems and value sets of the loaded packages only. |
| `level`    | query or body     | The lowest issue level to report: `info`, `warning` or `error`. Default: all issues.     |
| `language` | query or body     | Language tag, e.g. `de` or `de-DE`: the language of the validation messages and of the display names checked in terminology validation. Default: `validator.language`. |
| `strip-narrative` | query or body | `true` leaves the narrative of the resource out of the validation, `false` validates it. Default: `validator.strip-narrative`. See [Narrative](#narrative). |
| `mode`     | body              | Accepted for compatibility with the standard operation.                                  |

A query parameter takes precedence over the same parameter in the body.

### Why `$validate-bundle`

`$validate-bundle` is for validating many resources at once. It is an operation of this service,
not of the FHIR standard, and it is there for three reasons.

- **One request per resource is wasteful.** Every request pays for its own round trip over the
  network and for its own HTTP handling, and a client has to keep many requests going at once to
  load the service. Packing the resources into one Bundle and sending that is much cheaper: in
  our [measurement](#performance) the same resources went through 1.3-1.5 times faster in a
  bundle, with the client on the same machine, where a round trip costs next to nothing. One
  client with one bundle also uses several engines by itself, as the service spreads the
  entries over the engines that are free.
- **`$validate` answers a Bundle with one `OperationOutcome`.** A Bundle sent to `$validate` is
  validated as one resource, as the standard operation does it, so the issues of all its entries
  come back in a single list. To find out which resource an issue belongs to, the client has to
  take apart the FHIRPath location of every issue (`Bundle.entry[17].resource...`).
- **`$validate-bundle` answers with one `OperationOutcome` per resource.** The response is a
  Bundle of type `batch-response` that always has as many entries as the request Bundle, in the
  same order and with the same `fullUrl`. Entry *n* of the response is the result for entry *n*
  of the request: its `response.outcome` is the `OperationOutcome` of that resource and its
  `response.status` says whether the resource is valid (`200`) or not (`400`). A resource without
  issues gets an `OperationOutcome` too ("All OK"), and so does an entry without a resource, so
  the two Bundles can be walked side by side.

```bash
curl -X POST 'http://localhost:8080/$validate-bundle' \
     -H 'Content-Type: application/fhir+json' --data-binary @bundle.json
```

```json
{
  "resourceType": "Bundle",
  "type": "batch-response",
  "entry": [
    {
      "fullUrl": "urn:uuid:0c3151bd-1cbf-4d64-b04d-cd9187a4c6e0",
      "response": {
        "status": "200",
        "outcome": {
          "resourceType": "OperationOutcome",
          "issue": [
            { "severity": "information", "code": "informational", "details": { "text": "All OK" } }
          ]
        }
      }
    }
  ]
}
```

The request Bundle needs a `type` and an `entry`; which type it is does not matter (`collection`
will do), and the Bundle itself is not validated: every
entry is validated on its own, exactly as `$validate` would validate it, with the parameters of
the request applied to each. References between the entries are therefore not resolved. To
validate a Bundle as a whole (a document or a message, for example), send it to `$validate`.

### Web page

The service has a small web page at `/` for trying a resource by hand:

- **Validate**: paste a resource into the editor (or open a file), set the parameters of
  `$validate` if needed, and press *Validate* (or Ctrl+Enter). The returned `OperationOutcome` is
  shown as a table: severity, message, FHIRPath location, line and column, issue type. A click
  on a row puts the cursor on that place in the editor. The table can be filtered by severity
  and by text; the request id shown above it finds the request in the logs and traces.
- **About**: version, FHIR release, loaded packages, pool size and health of this instance, from
  `/actuator/info` and `/actuator/health`.

The page sends the resource only to the service it was loaded from and keeps nothing in the
browser but the choice of the theme. It loads nothing from other hosts: the editor (CodeMirror)
and the components (Basecoat) are part of the service, and a Content-Security-Policy forbids
anything else.

To tell where an issue is, every `OperationOutcome.issue` now carries the extensions the HL7
validator uses: `operationoutcome-issue-line`, `operationoutcome-issue-col` (position in the
JSON that was sent; for `$validate-bundle`, in the resource of the entry) and
`operationoutcome-message-id`.

### Narrative

The narrative of a resource (its top-level `text` element) is XHTML for people to read. Checking
it costs time and says nothing about the data, so by default the service takes it out before the
resource goes to the validator:

- the XHTML of the narrative is not checked;
- the best practice warning `dom-6` ("a resource should have narrative") is not reported for a
  resource that has a narrative, since it was the service that took it out. A resource without one
  still gets the warning;
- only the narrative of the resource itself (of every entry, for `$validate-bundle`) is taken out.
  Narratives of contained resources and `Composition.section.text` are validated as usual.

To validate narratives too, set `validator.strip-narrative: false` for the whole service, or
send `strip-narrative=false` with a request:

```sh
curl -X POST 'http://localhost:8080/$validate?strip-narrative=false' \
     -H 'Content-Type: application/fhir+json' --data-binary @patient.json
```

> **Changed:** this setting replaces `validator.remove-text`, which did not control the narrative
> of the validated resource.

## Configuration

Settings come from `application.yaml` or from command-line arguments. The shipped file is
[src/main/resources/application.yaml](src/main/resources/application.yaml): it sets only what
differs from the defaults below and lists the other settings as comments, each with its default.

| Property | Default | Description |
|---|---|---|
| `server.port` | `8080` | HTTP port. |
| `validator.sv` | `4.0.1` | FHIR version. Only R4 is supported. |
| `validator.ig` | none (the shipped file loads IPS 2.0.1 and US Core 9.0.0) | FHIR packages to load, as `name#version`. Their dependencies are loaded automatically. |
| `validator.poolSize` | number of CPU cores | Number of validation engines. The cores are those available to the JVM: in a container, its CPU limit. |
| `validator.cloneEngines` | `true` | `true`: engines 2..N are copies of the first one and share its loaded definitions. `false`: every engine loads the packages itself. See [Recommendations](#cloned-engines). |
| `validator.bundleParallelism` | the pool size | The most engines one `$validate-bundle` request may use. `1` validates the entries one after another. |
| `validator.queueSize` | 8 per engine | How many requests may wait for a free engine; further ones get 503. |
| `validator.acquireTimeout` | `30s` | How long a request may wait for a free engine before it gets 503. |
| `validator.tx-server` | none | URL of a terminology server. Without one, codes are checked against the code systems and value sets of the loaded packages only: a code of a system no package has (LOINC, SNOMED CT) is not checked, and a profile that tells its resources apart by such a code (the slices of an IPS bundle) cannot be matched. |
| `validator.tx-log` | none (no log) | File for the log of terminology server calls. |
| `validator.tx-cache` | `default-tx-cache` in the temporary directory, chosen by the HL7 validator | Folder for the terminology cache. Used only with a terminology server. |
| `validator.language` | `en` | Default language of the validation messages and of the display names checked in terminology validation, e.g. `de`. A request can override it with the `language` parameter. |
| `validator.sct` | the international edition | SNOMED CT edition for terminology validation: an edition code (`731000124108`) or an alias of the HL7 validator (`intl`, `us`, ...). Same as `-sct` of the HL7 validator. |
| `validator.unknown-codesystems-cause-errors` | `false` | Whether a code from a code system that neither the validator nor the terminology server knows is reported as an error (`true`) or as a warning (`false`). Same as `-unknown-codesystems-cause-errors` of the HL7 validator. |
| `validator.allow-example-urls` | `true` | `true`: example URLs in a resource (`http://example.org/...`, `http://acme.com/...`) are accepted. `false`: they are reported as errors, which is what the HL7 validator does by default. Same as `-allow-example-urls` of the HL7 validator. |
| `validator.strip-narrative` | `true` | `true`: the narrative of a resource is left out of the validation. `false`: it is validated. A request can override it with the `strip-narrative` parameter. See [Narrative](#narrative). |
| `validator.trust-all-certificates` | `false` | `true` accepts any certificate of an HTTPS server (package registries, terminology server). Insecure; for testing against self-signed certificates only. Prefer a truststore, see [Fetching FHIR packages](#fetching-fhir-packages-proxy-and-truststore). |
| `validator.disable-hostname-verifier` | `false` | `true` does not check the host name of an HTTPS server against its certificate. Insecure; for testing only. |
| `otel.*` | metrics and logs exported, traces off | OpenTelemetry export. `otel.sdk.disabled=true` turns it off. See [Observability](#observability). |

Property names are matched loosely (Spring Boot relaxed binding): `validator.tx-server` and
`validator.txServer`, or `validator.poolSize` and `validator.pool-size`, are the same property.
As environment variables, write them in upper case with `_` instead of `.` and without dashes:
`VALIDATOR_TXSERVER`, `VALIDATOR_POOLSIZE`, `VALIDATOR_IG_0` for the first package of the list.

The packages loaded by default:

```yaml
validator:
  sv: '4.0.1'
  ig:
    - 'hl7.fhir.uv.ips#2.0.1'    # International Patient Summary
    - 'hl7.fhir.us.core#9.0.0'   # US Core
```

They are examples; replace them with the packages you validate against. The same settings as
command-line arguments:

```bash
java -XX:-DontCompileHugeMethods -jar validator-service.jar \
     --server.port=3500 \
     --validator.poolSize=4 \
     --validator.ig[0]=hl7.fhir.us.core#9.0.0 \
     --validator.tx-server=https://terminology.example.org/fhir
```

### Externalizing application.yaml

Spring Boot picks up `./application.yaml` and `./config/application.yaml` next to the JAR
automatically. To use another location:

```bash
java -jar validator-service.jar --spring.config.additional-location=file:/path/to/application.yaml
```

`spring.config.additional-location` overrides the bundled defaults and keeps the rest;
`spring.config.location` replaces them completely. Both can also be set as JVM options or as
environment variables (`SPRING_CONFIG_ADDITIONAL_LOCATION`).

For the Docker image see [Configuration file](#configuration-file).

## Fetching FHIR packages (proxy and truststore)

At startup the service downloads the packages from `validator.ig` and their dependencies from
the FHIR package registries into the local package cache (`~/.fhir/packages`), unless they are
there already. Behind a proxy, pass the proxy and, if TLS is intercepted, a truststore
(JKS or PKCS12) to the JVM:

```bash
java -Dhttp.proxyHost=<proxy_host> -Dhttp.proxyPort=3128 \
     -Dhttps.proxyHost=<proxy_host> -Dhttps.proxyPort=3128 \
     -Dhttp.nonProxyHosts='*.example.org' \
     -Djavax.net.ssl.trustStore=/path/to/truststore.jks \
     -XX:-DontCompileHugeMethods -jar validator-service.jar
```

Add `-Dhttps.proxyUser=...` and `-Dhttps.proxyPassword=...` if the proxy asks for credentials.
In a container the same options go into the environment variable `JAVA_TOOL_OPTIONS`, not into
`command`; see [JVM options](#jvm-options-heap-proxy-truststore).
The truststore needs the certificates for:

- https://packages.fhir.org/
- https://packages2.fhir.org/
- https://simplifier.net
- your terminology server, if any

The startup log shows the packages as they are fetched. A package that cannot be loaded (it is
not in the registries, the download fails, or the validator refuses it as invalid) does not stop
the service: it is logged as an error (`Could not load the FHIR package ...`, and once more in a
summary after the last package) and left out, and so is only that package if it is a dependency of
another one. Resources that need its definitions are then reported as using an unknown profile or
code system. To get such a package in, put it into the package cache by hand and restart.

## Health and info

The service has two management endpoints, both provided by Spring Boot Actuator under
`/actuator`. No other Actuator endpoint is exposed.

**Health** tells whether the service works:

| Path                         | Use                                                        |
|------------------------------|------------------------------------------------------------|
| `/actuator/health`           | Overall status, for monitoring and load balancers.         |
| `/actuator/health/readiness` | Readiness probe: the service can take requests.            |
| `/actuator/health/liveness`  | Liveness probe: the process is not stuck beyond repair.    |

Each answers `200` with `{"status":"UP"}`, or `503` with another status. The answers carry no
details about the service. The health does not depend on the load: a service whose engines are
all busy is still up and ready, and answers the requests it cannot take with `503` itself (see
[Recommendations](#pool-size-and-overload)). For the use as Kubernetes probes see
[Health probes](#health-probes).

**Info** tells what the instance is. `GET /actuator/info`:

```json
{
  "validator": {
    "appVersion": "1.0.0",
    "hapiValidatorVersion": "7.0.10",
    "fhirVersion": "4.0.1",
    "implementationGuides": ["hl7.fhir.uv.ips#2.0.1", "hl7.fhir.us.core#9.0.0"],
    "terminologyServer": "https://terminology.example.org/fhir",
    "poolSize": 8
  },
  "build": {
    "group": "io.github.firechart",
    "artifact": "validator-service",
    "name": "validator-service",
    "version": "1.0.0",
    "time": "1980-02-01T00:00:00Z"
  }
}
```

`terminologyServer` is absent when none is configured. `build.time` is a fixed date: the build
is reproducible and does not record when it ran.

It shows the configuration, including the address of the terminology server; restrict the
access to it at your gateway if that is not for everyone. The implementation guides that were
actually loaded, with their canonical URLs, are in `GET /metadata`.

> **Changed:** this information used to be served at `GET /info`. That path no longer exists;
> the content is the same, now under the `validator` key of `/actuator/info`, with `poolSize`
> added.

## Observability

The service has built-in OpenTelemetry support and exports traces, metrics and logs over OTLP
to any compatible backend:

- **traces** show where the time of a request goes: waiting for an engine, parsing, validation,
  and every single call to the terminology server; a bundle becomes a tree of its entries;
- **metrics** give the same picture in aggregate: duration of validation by phase, with and
  without terminology, the load of the engine pool, rejected requests;
- **logs** carry the trace id and the request id on every line, so a log line leads to its trace
  and back.

![Trace of a $validate request: the server span, the wait for an engine, the validation of an
Observation, its parsing and six calls to the terminology server, the last of which takes 3.4 of
the 4.1 seconds](./static/trace-validate.png)

*A `$validate` request with terminology validation. Nearly all of its 4.1 s is one slow
`$validate-code` call to the terminology server.*

The export is configured with the standard `otel.*` properties:

```yaml
otel:
  exporter:
    otlp:
      endpoint: 'https://otel-collector.example.org'   # OTLP over HTTP
      protocol: 'http/protobuf'
  traces:
    exporter: otlp    # none in the bundled application.yaml
  metrics:
    exporter: otlp
  logs:
    exporter: otlp
```

`otel.sdk.disabled=true` turns everything off. In the bundled `application.yaml` metrics and
logs are exported and traces are not; set `otel.traces.exporter` to `otlp` to get the traces.
The exporter does not follow redirects, so give the endpoint with its final scheme (`https://`
if the collector redirects from `http://`).

### Request identifier

Every request has an identifier: the value of the `X-Request-Id` request header, or a generated
UUID when the header is missing or malformed. It is returned in the `X-Request-Id` response
header, written to every log line of the request together with the trace id
(`[<trace_id> <request_id>]`), and set on the server span as `validator.request.id`. The W3C
`traceparent` header of the client is honoured, so the trace continues the trace of the caller.

### Traces

```
POST /$validate                        server span
  validator.engine.acquire             waiting for a free engine
  validator.resource Patient           one resource, start to finish
    validator.parse                    JSON to the element model
    terminology POST $validate-code    one span per HTTP call to the terminology server

POST /$validate-bundle
  validator.bundle
    validator.engine.acquire
    validator.bundle.worker            one per engine that works on the bundle
      validator.resource Patient       one per entry, with the same children as above
```

A `validator.resource` span carries the resource type, its size, the outcome (`valid`,
`invalid`, `failed`), the number of errors and warnings, and where the time went:
`validator.time.parse_ms`, `validator.time.terminology_ms`, `validator.time.fhirpath_ms` and
`validator.time.without_terminology_ms`. For a bundle entry it also has the index and the
`fullUrl` of the entry. A bundle produces one span per entry, so sample the traces if you
validate large bundles all the time (`otel.traces.sampler`).

Terminology spans have the URL without its query string, the HTTP status and the duration.
Answers that come from the terminology cache make no HTTP call and no span; their time still
counts as terminology time of the resource.

### Metrics

| Metric | Unit | Attributes | Meaning |
|--------|------|------------|---------|
| `validator.resource.duration` | s | operation, resource type, terminology, outcome | Validation of one resource: a `$validate` request or one bundle entry. |
| `validator.resource.phase.duration` | s | operation, terminology, phase | The same time split into `parse`, `terminology` and `validation` (the rest). The three add up to the duration. |
| `validator.resource.size` | By | operation | Size of the validated resource. |
| `validator.bundle.duration` | s | terminology | Validation of all entries of a bundle. |
| `validator.bundle.entries` | entries | | Entries per bundle. |
| `validator.bundle.engines` | engines | | Engines that worked on a bundle. |
| `validator.terminology.request.duration` | s | HTTP method, terminology operation, server, outcome | One HTTP call to the terminology server. |
| `validator.pool.acquire.duration` | s | operation | Wait for a free engine. |
| `validator.pool.engines` | engines | state (`busy`, `idle`) | Engines of the pool by state. |
| `validator.pool.waiting` | requests | | Requests waiting for an engine. |
| `validator.pool.requests` | requests | | Requests inside the service; the limit is pool size + queue size. |
| `validator.pool.rejected` | requests | reason (`queue_full`, `acquire_timeout`) | Requests answered with 503. |

The attribute `validator.terminology` tells whether terminology validation was on for the
request, so the same metric shows validation with and without the terminology server. The HTTP
server metrics (`http.server.request.duration`) come from the OpenTelemetry Spring Boot starter.

To see what the terminology server costs: compare `validator.resource.phase.duration` for
`phase=terminology` with the other phases, and `validator.terminology.request.duration` with
the response times the terminology server reports itself. A validation engine is held for the
whole validation, calls to the terminology server included, so the throughput of the service
cannot exceed pool size / time per resource.

## Docker

The released images are `ghcr.io/firechart/hapi-validator:<version>` (see
[Quick start](#docker)). The examples below use an image built locally; with a released one, put
its name in place of `validator-service`.

The [Dockerfile](Dockerfile) builds a runtime image from a JAR that was built beforehand:

```bash
./mvnw clean package
docker build -t validator-service .
docker run -p 8080:8080 -e JAVA_TOOL_OPTIONS=-Xmx4g validator-service
```

- The image is based on `eclipse-temurin:25-jre-noble` and runs as an unprivileged user.
- JVM options (heap, proxy, truststore) go into `JAVA_TOOL_OPTIONS`, not into `command`
  (see [below](#jvm-options-heap-proxy-truststore)).
- Settings are passed as environment variables or as a mounted `application.yaml`
  (see [below](#configuration-file)).
- The service runs as the user `validator` (uid 10001).

### JVM options (heap, proxy, truststore)

Every option that the `java` command takes before `-jar` can be passed to the container in the
environment variable `JAVA_TOOL_OPTIONS`: the heap (`-Xmx`), and all `-D` system properties, such
as the proxy (`-Dhttps.proxyHost`, `-Dhttps.proxyPort`, `-Dhttp.nonProxyHosts`, ...) and the
truststore (`-Djavax.net.ssl.trustStore` with the path of the `.jks` file,
`-Djavax.net.ssl.trustStoreType`, `-Djavax.net.ssl.trustStorePassword`). The JVM reads the
variable itself at startup, and says so in the first line of the log (`Picked up
JAVA_TOOL_OPTIONS: ...`).

The `command` element of Docker Compose (and the arguments after the image name of `docker run`)
does not work for this. The image starts `java ... -jar validator-service.jar` as its entrypoint,
and Docker appends the command to it. What is written there comes after the JAR, so it is an
argument of the application and not an option of the JVM: a `-D...` there is silently ignored,
and a whole `java -D... -jar ...` line there does not replace the entrypoint.

```yaml
services:
  validator:
    image: validator-service
    ports: ["8080:8080"]
    environment:
      JAVA_TOOL_OPTIONS: >-
        -Xmx4g
        -Dhttp.proxyHost=proxy.example.org -Dhttp.proxyPort=3128
        -Dhttps.proxyHost=proxy.example.org -Dhttps.proxyPort=3128
        -Dhttp.nonProxyHosts=localhost|*.example.org
        -Djavax.net.ssl.trustStore=/app/truststore.jks
        -Djavax.net.ssl.trustStoreType=JKS
        -Djavax.net.ssl.trustStorePassword=changeit
    volumes:
      - ./truststore.jks:/app/truststore.jks:ro
```

The options are separated by spaces (`>-` joins the lines into one), and the truststore is a file
on the host that is mounted into the container at the path the option names. With `docker run`
the same is `-e JAVA_TOOL_OPTIONS="-Xmx4g -Dhttps.proxyHost=..."` and
`-v ./truststore.jks:/app/truststore.jks:ro`. Because the JVM prints the variable at startup, a
password in it ends up in the log.

### Configuration file

To keep the configuration outside of the image, mount your own `application.yaml` at
`/app/config/application.yaml`. The service reads it automatically, no option is needed:

```bash
docker run -p 8080:8080 \
  -v /srv/validator/application.yaml:/app/config/application.yaml:ro \
  validator-service
```

```yaml
# docker-compose.yaml
services:
  validator:
    image: validator-service
    ports: ["8080:8080"]
    volumes:
      - ./application.yaml:/app/config/application.yaml:ro
```

The file needs only the settings you change; everything else keeps the defaults of the bundled
`application.yaml`. A list is replaced as a whole: if the file has `validator.ig`, only the
packages listed there are loaded.

```yaml
validator:
  poolSize: 4
  ig:
    - 'hl7.fhir.us.core#9.0.0'
  tx-server: 'https://terminology.example.org/fhir'
  tx-cache: /data/tx-cache
```

Mount the file, not a volume of its own over `/app/config`: a named volume there would be empty
and hide nothing, but also bring no file. In Kubernetes the same path is the mount point of a
ConfigMap with the key `application.yaml`. Environment variables override the file.

### Volumes

A container loses what the service writes when it is removed. Three directories are worth
keeping in volumes:

| Directory in the container       | Content | Setting |
|----------------------------------|---------|---------|
| `/home/validator/.fhir/packages` | FHIR package cache: the downloaded packages. Without a volume they are downloaded again on every start of a new container. | fixed (`~/.fhir/packages`) |
| `/data/tx-cache`                 | Terminology cache: answers of the terminology server. Without a volume every new container asks the server again. | `validator.tx-cache` |
| `/data/tx-log`                   | Log of the calls to the terminology server. | `validator.tx-log` (a file in that directory) |

The terminology cache and log are used only when a terminology server is configured, and only
at the paths you set; the log file must end with `.log`, `.txt`, `.htm` or `.html`.

```bash
docker run -p 8080:8080 \
  -e JAVA_TOOL_OPTIONS=-Xmx4g \
  -e VALIDATOR_TXSERVER=https://terminology.example.org/fhir \
  -e VALIDATOR_TXCACHE=/data/tx-cache \
  -e VALIDATOR_TXLOG=/data/tx-log/tx.log \
  -v validator-packages:/home/validator/.fhir/packages \
  -v validator-tx-cache:/data/tx-cache \
  -v validator-tx-log:/data/tx-log \
  validator-service
```

The same with Docker Compose (a complete file is [docker-compose.yaml](docker-compose.yaml)):

```yaml
services:
  validator:
    image: validator-service
    ports: ["8080:8080"]
    environment:
      JAVA_TOOL_OPTIONS: -Xmx4g
      VALIDATOR_TXSERVER: https://terminology.example.org/fhir
      VALIDATOR_TXCACHE: /data/tx-cache
      VALIDATOR_TXLOG: /data/tx-log/tx.log
    volumes:
      - validator-packages:/home/validator/.fhir/packages
      - validator-tx-cache:/data/tx-cache
      - validator-tx-log:/data/tx-log

volumes:
  validator-packages:
  validator-tx-cache:
  validator-tx-log:
```

Named volumes take the owner of these directories from the image, so the service can write to
them. A host directory mounted instead (`-v /srv/validator/packages:/home/validator/.fhir/packages`)
keeps the owner it has on the host: make it writable for uid 10001
(`chown -R 10001 /srv/validator/packages`).

The package cache can also be filled in advance: a volume that already holds the packages lets
the service start without access to the package registries.

### Health probes

`GET /actuator/health/readiness` and `GET /actuator/health/liveness` answer `200` with
`{"status":"UP"}`. The HTTP port opens only after the packages are loaded and the engine pool is
ready, so until then the probes get no connection at all; give the startup enough time
(half a minute with the default packages, several minutes on the first run, when the packages
are downloaded). For Kubernetes:

```yaml
startupProbe:
  httpGet: { path: /actuator/health/readiness, port: 8080 }
  periodSeconds: 5
  failureThreshold: 120        # up to 10 minutes to start
readinessProbe:
  httpGet: { path: /actuator/health/readiness, port: 8080 }
  periodSeconds: 10
livenessProbe:
  httpGet: { path: /actuator/health/liveness, port: 8080 }
  periodSeconds: 10
```

The probes do not depend on the load: a service whose engines are all busy is still ready, and
answers the requests it cannot take with `503` (see [Recommendations](#pool-size-and-overload)).
Only the health endpoint of Spring Boot Actuator is exposed.

Release tags (`vX.Y.Z` on `main`) publish the image as `ghcr.io/firechart/hapi-validator`.

## Recommendations

### JVM option `-XX:-DontCompileHugeMethods`

Always start the service with `-XX:-DontCompileHugeMethods`. By default the JVM does not
JIT-compile methods larger than 8000 bytes of bytecode, and one of the validator's hottest
methods is above that limit, so without the option it runs in the interpreter. In a benchmark
of an early build the option raised throughput from 377 to 1227 requests/s with 8 engines.

The Docker image already sets it. When you run the JAR yourself, pass it on the command line.

### Pool size and overload

Each engine validates one request at a time, so there is no point in more engines than CPU
cores. Additional engines are cheap: about 20 MB of heap each with the default packages.

When more requests arrive than the engines can handle, up to `validator.queueSize` of them wait,
each for at most `validator.acquireTimeout`. The rest get `503` with `Retry-After: 5`; clients
should retry after that delay. A request body can be up to 100 MB and is held in memory while
the request waits, so with large requests keep the queue small or the heap large.

### Cloned engines

By default (`validator.cloneEngines=true`) only the first engine loads the packages; the others
are copies that share its loaded definitions. Compared with engines that each load the packages
themselves, a pool of 8 engines started in 27 s instead of 165 s in a benchmark of an early
build, used 0.9 GB
of heap instead of 5.4 GB, and handled 1719 requests/s instead of 1227. The validation results
were the same in our check. That check did not cover terminology servers or runs longer than a
few minutes; if you see differences between requests there, set the option to `false` and
report the case.

### One instance per heavy implementation guide

Every package listed in `validator.ig` is loaded together with all of its dependencies. Large
implementation guides often depend on different versions of the same packages (for example
`hl7.terminology`), so combining several of them in one instance puts several versions of the
same dependency into memory side by side. In practice this lowers validation throughput
considerably, in addition to the extra memory and startup time.

An instance pays for everything it has loaded, whatever a resource is validated against. A
benchmark of version 0.1.0, 8 engines and 8 clients, on another machine than the one of
[Performance](#performance):

| Load                                   | IPS only | US Core only | IPS and US Core |
|----------------------------------------|---------:|-------------:|----------------:|
| Packages loaded, with dependencies     | 11       | 20           | 24              |
| IPS examples, requests/s               | 720      | -            | 739             |
| US Core examples, requests/s           | -        | 1870 - 1910  | 1450 - 1520     |
| Bundle of 745 base resources, bundles/s | 10.2    | 6.9 - 8.8    | 6.7 - 8.8       |
| Heap, MB                               | 474      | 891          | 929             |
| Startup, s                             | 20       | 31 - 33      | 27 - 33         |

Two runs of the same instance differ by up to 20 %, so only the larger differences count: the
US Core examples are slower next to IPS, and the IPS-only instance is the lightest.

These two guides share most of their dependencies, so the difference is moderate; guides with
separate dependency trees add up.

If you need several heavy implementation guides that do not share the same dependency versions,
run a separate instance (container) for each of them, each with only its own guide in
`validator.ig`, and route requests to the instance that holds the profile in question.

The startup log names every package as it is loaded (`Load hl7.terminology.r4#7.1.0 - 4072
resources`), so it shows how many versions of the same dependency an instance ends up with.

## Development

```bash
./mvnw spotless:apply   # format the code (palantir-java-format)
./mvnw test             # unit tests
./mvnw verify           # unit and integration tests, format check
```

The integration tests load the default packages and take a few minutes. The version comes from
git tags: a commit tagged `v1.2.3` builds version `1.2.3`, later commits build
`1.2.4-alpha.0.N`.

### Web page

The page is plain HTML, CSS and JavaScript in
[src/main/resources/static](src/main/resources/static): `index.html`, `assets/app.js` and
`assets/app.css` are edited directly, there is no build step for them. Three files in `assets`
are generated from npm packages and committed, so that the Maven build needs no Node:
`editor.js` (CodeMirror 6), `basecoat.css` and `basecoat.js` (Basecoat, shadcn/ui components for
plain HTML). To update them:

```bash
cd frontend
npm ci
npm run build
```

While working on the page, start the service with
`--spring.web.resources.static-locations=file:src/main/resources/static/` to see changes
without rebuilding the JAR.

## Performance testing

[benchmark/run.sh](benchmark/run.sh) starts the service with several pool sizes and measures
startup time, memory, throughput and latency; [benchmark/RESULTS.md](benchmark/RESULTS.md)
holds the results. [benchmark/run-docker.sh](benchmark/run-docker.sh) does the same with the
Docker image, without a build; with `BENCH_BUNDLE=same` it sends the same resources one by one
and in one bundle, as in [Performance](#performance). [benchmark/run-remote.sh](benchmark/run-remote.sh) measures
throughput and latency of a service that is already running, such as a deployed one.

## License

This project is licensed under the **Apache License 2.0**. See [LICENSE](LICENSE).
