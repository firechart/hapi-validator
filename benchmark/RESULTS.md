# Benchmark results

How many resources per second the released Docker image of the service validates, for several
sizes of the validation engine pool, when the same resources are sent one by one (`$validate`)
and all in one bundle (`$validate-bundle`). Reproduce with
`BENCH_BUNDLE=same benchmark/run-docker.sh` (see the comments in the script).

## Setup, 2026-12-18

- Version: 0.2.0, the image `ghcr.io/firechart/hapi-validator:latest`, HL7 validator core 7.0.10,
  the JRE of the image (Temurin 25), `-Xmx4g`.
- Machine: a workstation with an Intel Core i7-12700 (8 performance and 4 efficiency cores, 20
  threads), 32 GB RAM, Windows 11, power scheme "High performance". Docker Desktop (WSL 2) with
  20 CPUs and 16 GB.
- Implementation guides: `hl7.fhir.uv.ips#2.0.1`, `hl7.fhir.us.core#9.0.0`. No terminology server.
- Resources: the 230 example resources of US Core (14.7 KB on average, 3.4 MB together).
  One by one: `POST /$validate`, round-robin. In a bundle: `POST /$validate-bundle` with one
  Bundle that holds all 230 of them, made by `benchmark/MakeBundle.java`.
- Load generator (`benchmark/LoadTest.java`, JDK 21) on the Windows host of the same machine,
  through the published port of the container. Clients send requests one after another without
  think time.
- Each measurement: 5 s warm-up, 20 s measured, after a 30 s JIT warm-up per container start.
- `BENCH_BUNDLE=same benchmark/run-docker.sh benchmark/results-v0.2.0-docker-single-vs-bundle.jsonl
  1 4 8 12`. The pool of 8 was run twice (`...-run2.jsonl`); such cells have two values or a
  range.

## Resources per second

N is the pool size. For a bundle the number is 230 times the bundles per second.

| Pool size | One by one, N clients | One by one, 2N clients | In a bundle, 1 client | In a bundle, N clients |
|----------:|----------------------:|-----------------------:|----------------------:|-----------------------:|
| 1         | 217                   | 342                    | 460                   | -                      |
| 4         | 684                   | 899                    | 1220                  | 1360                   |
| 8         | 1177 / 1194           | 1309 / 1316            | 1140 / 1150           | 1900 / 1770            |
| 12        | 1408                  | 1440                   | 1060                  | 1840                   |

## One by one

| Pool size | Clients | Resources/s | p50, ms  | p95, ms   | p99, ms   |
|----------:|--------:|------------:|---------:|----------:|----------:|
| 1         | 1       | 217         | 3.7      | 9.5       | 20.3      |
| 1         | 2       | 342         | 4.3      | 13.6      | 37.0      |
| 4         | 1       | 227         | 3.4      | 9.1       | 19.4      |
| 4         | 4       | 684         | 4.6      | 12.1      | 27.5      |
| 4         | 8       | 899         | 7.1      | 18.2      | 33.7      |
| 8         | 1       | 234 / 225   | 3.3-3.5  | 9.1       | 19.3      |
| 8         | 8       | 1194 / 1177 | 5.1-5.2  | 14.7-15.0 | 35.1-36.2 |
| 8         | 16      | 1316 / 1309 | 10.0     | 23.5-24.2 | 51.2-51.9 |
| 12        | 1       | 238         | 3.3      | 9.1       | 18.7      |
| 12        | 12      | 1408        | 6.3      | 19.8      | 47.9      |
| 12        | 24      | 1440        | 13.7     | 34.5      | 67.7      |

## In a bundle

The latencies are those of a whole bundle of 230 resources.

| Pool size | Clients | Bundles/s   | Resources/s | p50, ms    | p95, ms     |
|----------:|--------:|------------:|------------:|-----------:|------------:|
| 1         | 1       | 2.0         | 460         | 494        | 567         |
| 4         | 1       | 5.3         | 1220        | 188        | 218         |
| 4         | 4       | 5.9         | 1360        | 689        | 760         |
| 8         | 1       | 5.0 / 5.0   | 1140 / 1150 | 199 / 200  | 236 / 227   |
| 8         | 8       | 8.3 / 7.7   | 1900 / 1770 | 966 / 1025 | 1060 / 1147 |
| 12        | 1       | 4.6         | 1060        | 209        | 261         |
| 12        | 12      | 8.0         | 1840        | 1262       | 3870        |

## Startup and memory

The memory is that of the container as Docker reports it (the whole JVM), not the heap in use.
The FHIR packages were in a volume already, so the startup time has no download in it.

| Pool size | Startup, s | Container memory after startup, MB | After the load, MB |
|----------:|-----------:|-----------------------------------:|-------------------:|
| 1         | 17         | 2396                               | 3363               |
| 4         | 18         | 2354                               | 2950               |
| 8         | 18 / 18    | 2397 / 2916                        | 3811 / 3862        |
| 12        | 18         | 2454                               | 4648               |

## Observations

- The same resources go through 1.3-1.5 times faster in a bundle than one by one when the
  service is fully loaded: 1360 against 899 resources/s with 4 engines, 1770-1900 against
  1309-1316 with 8, 1840 against 1440 with 12. With one engine it is 460 against 217-342.
- One client with a bundle gets as much out of the service as a client per engine with single
  resources, up to 4 engines (1220 against 684 resources/s); the service spreads the entries
  over the free engines itself. It takes one more engine per 50 entries, so a bundle of 230
  uses about 5 of them, and a larger pool does not make a lone bundle faster (1220 with 4
  engines, 1140-1150 with 8, 1060 with 12).
- One by one, throughput scales against one client on one engine (217 resources/s) 3.2x with 4
  engines, 5.4-5.5x with 8 and 6.5x with 12. Twice as many clients as engines add 30 % with 4
  engines, 10 % with 8 and nothing with 12, where the machine is full: it has 8 performance
  cores, and the load generator runs on it as well.
- One client is as fast on a large pool as on a small one (217-238 resources/s, 3.3-3.7 ms);
  the pool matters only when requests arrive at the same time.
- Startup takes 17-18 s whatever the pool size, as the engines are copies of the first one.
- Two runs of the pool of 8 differ by 1-2 % for single resources and by 7 % for bundles under
  load. A difference smaller than that says nothing.
- The power settings of the machine matter more than anything measured here: with the default
  scheme of this workstation ("HP Optimized") the same image was about 3 times slower (78
  instead of about 240 resources/s with one client). That series is not kept. On a machine that
  validates slowly, check the power settings (of Windows, of the BIOS, the CPU governor of
  Linux) first.

## Earlier measurements

Measurements of earlier builds (the JVM option `-XX:-DontCompileHugeMethods`, cloned engines,
one implementation guide per instance, version 0.1.0 by pool size) were made on another machine
and are not kept here; they are in the history of this file in git.
