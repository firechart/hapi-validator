# Benchmark results

How the service scales with the size of the validation engine pool. Reproduce with
`benchmark/run.sh` (see the comments in the script).

## Baseline, 2026-12-17

- Version: `0.0.1-alpha.0.1` (commit `6ff0c3b` plus uncommitted changes), HL7 validator core 7.0.10.
- Machine: AMD Ryzen 9 3900 (12 cores / 24 threads), 64 GB RAM, Windows 11, Oracle JDK 25.0.5.1,
  `-Xmx24g`, default GC (G1). Load generator on the same machine.
- Implementation guides: `hl7.fhir.uv.ips#2.0.1`, `hl7.fhir.us.core#9.0.0`. No terminology server.
- Each measurement: 5 s warm-up, 20 s measured, after a 30 s JIT warm-up per server start.

### Startup and memory

Heap in use after a full GC, before any request.

| Pool size | Startup, s | Heap used, MB | MB per engine |
|----------:|-----------:|--------------:|--------------:|
| 1         | 27         | 784           | 784           |
| 2         | 68         | 1442          | 721           |
| 4         | 92         | 2762          | 691           |
| 8         | 168        | 5406          | 676           |

### Single resources

`POST /$validate` with the 230 US Core example resources, round-robin. Clients send requests
one after another without think time.

| Pool size | Clients | Requests/s | p50, ms | p95, ms | p99, ms |
|----------:|--------:|-----------:|--------:|--------:|--------:|
| 1         | 1       | 180        | 3.3     | 13.2    | 37.3    |
| 1         | 2       | 218        | 4.8     | 23.7    | 76.9    |
| 2         | 1       | 176        | 3.4     | 12.9    | 36.9    |
| 2         | 2       | 299        | 3.6     | 15.5    | 60.5    |
| 2         | 4       | 290        | 8.1     | 40.0    | 74.4    |
| 4         | 1       | 150        | 4.1     | 15.8    | 44.6    |
| 4         | 4       | 425        | 4.7     | 20.0    | 115.1   |
| 4         | 8       | 437        | 10.6    | 51.7    | 147.2   |
| 8         | 1       | 140        | 4.2     | 17.7    | 47.2    |
| 8         | 8       | 377        | 5.2     | 30.4    | 358.3   |
| 8         | 16      | 384        | 16.2    | 145.3   | 369.8   |

### Bundles

`POST /$validate-bundle` with one synthetic patient bundle of 745 entries.

| Pool size | Clients | Bundles/s | Entries/s | p50, ms | p95, ms |
|----------:|--------:|----------:|----------:|--------:|--------:|
| 1         | 1       | 1.4       | 1010      | 728     | 809     |
| 2         | 1       | 1.1       | 780       | 985     | 1144    |
| 2         | 2       | 1.4       | 1040      | 1416    | 1600    |
| 4         | 1       | 1.3       | 970       | 708     | 928     |
| 4         | 4       | 3.5       | 2570      | 1134    | 1442    |
| 8         | 1       | 1.0       | 750       | 1043    | 1212    |
| 8         | 8       | 5.1       | 3760      | 1594    | 2123    |

### Observations

- Throughput does not scale linearly with the pool: with clients = pool size, single resources
  go 180 -> 299 -> 425 -> 377 requests/s for 1 -> 2 -> 4 -> 8 engines. Eight engines are slower
  than four.
- The latency of a single request grows as engines are added, even with one client
  (p50 3.3 ms with 1 engine, 4.2 ms with 8), and the tail grows sharply (p99 37 -> 358 ms).
- Bundles scale better but also far from linearly: 8 engines give 3.7x the entries/s of one,
  and each bundle takes about twice as long as on an idle service.
- Memory is linear: about 0.7 GB of heap per engine for these two guides.
- Startup is linear as well: about 20 s per engine.

## With `-XX:-DontCompileHugeMethods`, 2026-12-17

Same build, machine and settings as the baseline; the only change is the JVM option
(`BENCH_JAVA_OPTS="-XX:-DontCompileHugeMethods" benchmark/run.sh benchmark/results-hugemethods.jsonl 1 4 8`).

### Why

Thread dumps taken under load (8 engines, 8 clients) showed no lock contention: not a single
thread was `BLOCKED`. Of the 155 runnable validation threads sampled, 115 were in
`InstanceValidator.checkPrimitive`, in the loop that scans a primitive value character by
character. GC pauses took 0.7 % of the time. The bytecode of `checkPrimitive` is 8315 bytes,
and HotSpot by default never JIT-compiles methods above 8000 bytes, so this loop ran in the
interpreter. It dominates because 93 % of the primitive characters in the US Core examples
belong to seven resources with large base64 attachments (up to 1.3 MB).

### Startup and memory

| Pool size | Startup, s | Heap used, MB |
|----------:|-----------:|--------------:|
| 1         | 33         | 781           |
| 4         | 77         | 2761          |
| 8         | 165        | 5409          |

### Single resources

| Pool size | Clients | Requests/s | Baseline | p50, ms | p95, ms | p99, ms |
|----------:|--------:|-----------:|---------:|--------:|--------:|--------:|
| 1         | 1       | 250        | 180      | 2.9     | 9.8     | 25.1    |
| 1         | 2       | 310        | 218      | 4.3     | 15.9    | 49.3    |
| 4         | 1       | 235        | 150      | 3.1     | 9.9     | 25.2    |
| 4         | 4       | 691        | 425      | 4.2     | 13.8    | 38.1    |
| 4         | 8       | 758        | 437      | 8.2     | 21.1    | 47.2    |
| 8         | 1       | 189        | 140      | 3.9     | 12.3    | 32.8    |
| 8         | 8       | 1227       | 377      | 4.7     | 15.1    | 40.7    |
| 8         | 16      | 1294       | 384      | 10.1    | 22.9    | 51.5    |

### Bundles

| Pool size | Clients | Bundles/s | Baseline | Entries/s | p50, ms | p95, ms |
|----------:|--------:|----------:|---------:|----------:|--------:|--------:|
| 1         | 1       | 1.6       | 1.4      | 1190      | 623     | 708     |
| 4         | 1       | 1.3       | 1.3      | 930       | 794     | 1022    |
| 4         | 4       | 2.7       | 3.5      | 1970      | 1490    | 1617    |
| 8         | 1       | 1.2       | 1.0      | 890       | 768     | 1252    |
| 8         | 8       | 4.7       | 5.1      | 3460      | 1746    | 1918    |

### Observations

- Single resources: 8 engines with 8 clients go from 377 to 1227 requests/s (3.3x), and the
  p99 falls from 358 to 41 ms. One engine with one client gains 39 %. Scaling 1 -> 4 -> 8
  engines is now 250 -> 691 -> 1227 requests/s, i.e. 4.9x for 8 engines.
- Bundles do not improve. The synthetic bundle has no large attachments, so its time goes
  elsewhere; a bundle still takes more than twice as long under load as on an idle service
  (623 ms alone, 1746 ms with 8 in parallel). This bottleneck is not yet identified.
- A single client is slower against a larger pool (250 -> 189 requests/s for 1 -> 8 engines).
  Requests rotate over the engines, so each engine's caches and JIT profile warm up more slowly;
  this explanation is not verified.
- Memory and startup are unchanged.

## Cloned engines (`validator.cloneEngines=true`), 2026-12-17

Option (off at the time of this measurement, the default now): only the first engine loads the packages, the others are created with the
`ValidationEngine` copy constructor. A copy has its own worker context (indexes, locks) and
shares the loaded resources (StructureDefinitions, ValueSets, CodeSystems) with the first one.
Same machine and settings, with `-XX:-DontCompileHugeMethods`
(`BENCH_APP_OPTS="--validator.cloneEngines=true" ... benchmark/run.sh benchmark/results-clone.jsonl 4 8 12`).

### Correctness check

The 274 US Core and IPS examples were validated one by one on a regular single engine, and the
issues (severity, code, text, expression) were recorded. Then a cloned pool of 8 engines got the
same files from 16 parallel clients, 6 passes, 1644 requests: every response had the same issues.
Not covered by this check: terminology validation against a server, bundles, runs longer than
a few minutes.

### Startup and memory

| Pool size | Startup, s | Separate engines | Heap used, MB | Separate engines |
|----------:|-----------:|-----------------:|--------------:|-----------------:|
| 4         | 31         | 77               | 841           | 2761             |
| 8         | 27         | 165              | 910           | 5409             |
| 12        | 28         | -                | 988           | -                |

### Single resources

| Pool size | Clients | Requests/s | Separate engines | p50, ms | p95, ms | p99, ms |
|----------:|--------:|-----------:|-----------------:|--------:|--------:|--------:|
| 4         | 1       | 243        | 235              | 3.0     | 9.9     | 25.1    |
| 4         | 4       | 977        | 691              | 2.9     | 9.7     | 25.9    |
| 4         | 8       | 1079       | 758              | 5.7     | 15.2    | 32.0    |
| 8         | 1       | 235        | 189              | 3.1     | 10.0    | 25.7    |
| 8         | 8       | 1719       | 1227             | 3.2     | 11.0    | 31.1    |
| 8         | 16      | 1692       | 1294             | 7.5     | 18.5    | 45.6    |
| 12        | 1       | 239        | -                | 3.0     | 9.8     | 25.7    |
| 12        | 12      | 2230       | -                | 3.7     | 13.2    | 38.2    |
| 12        | 24      | 2371       | -                | 8.1     | 19.4    | 46.6    |

### Bundles

| Pool size | Clients | Bundles/s | Separate engines | Entries/s | p50, ms | p95, ms |
|----------:|--------:|----------:|-----------------:|----------:|--------:|--------:|
| 4         | 1       | 1.4       | 1.3              | 1040      | 723     | 789     |
| 4         | 4       | 4.9       | 2.7              | 3650      | 806     | 853     |
| 8         | 1       | 1.4       | 1.2              | 1040      | 704     | 851     |
| 8         | 8       | 8.4       | 4.7              | 6260      | 949     | 1022    |
| 12        | 1       | 1.4       | -                | 1040      | 727     | 810     |
| 12        | 12      | 10.2      | -                | 7600      | 1132    | 1213    |

### Observations

- Startup and memory no longer depend on the pool size in practice: about 30 s, and about 20 MB
  of heap per additional engine instead of 0.7 GB.
- Throughput is higher too, which was not expected. With clients = pool size, single resources
  give 977 / 1719 / 2230 requests/s for 4 / 8 / 12 engines: 4.0x, 7.1x and 9.2x the one-client
  rate, on a 12-core machine that also runs the load generator.
- Bundles now scale as well: 8 parallel bundles take 949 ms each against 704 ms alone
  (1746 ms with separate engines), 8.4 bundles/s instead of 4.7.
- The single-client slowdown with a larger pool is gone (243 / 235 / 239 requests/s).
- This suggests that the earlier limit was the memory footprint: every engine working on its own
  0.7 GB copy of the same definitions. The suggestion fits all four observations but was not
  measured directly (no cache-miss counters were taken).

## One implementation guide per instance, 2026-12-17

Does an instance get slower when it holds more implementation guides? Three instances, all with
cloned engines and `-XX:-DontCompileHugeMethods`: IPS 2.0.1 only, US Core 9.0.0 only, and both
(`BENCH_APP_OPTS="--validator.cloneEngines=true --validator.ig[0]=..."`, `BENCH_RESOURCES` for
the IPS examples; results in `results-ig-*.jsonl` and `results-clone.jsonl`).

Packages loaded, dependencies included: IPS only - 11 (5 of them versions of `hl7.terminology`),
US Core only - 20 (7), both - 24 (8).

| Instance     | Startup, s | Heap, pool 1, MB | Heap, pool 8, MB |
|--------------|-----------:|-----------------:|-----------------:|
| IPS only     | 16-18      | 383              | 463              |
| US Core only | 26         | 746              | 869              |
| Both         | 27         | 777              | 912              |

Requests/s for single resources and bundles/s for the 745-entry synthetic bundle, whose
resources claim no profile of either guide:

| Load                        | Pool / clients | IPS only | US Core only | Both |
|-----------------------------|---------------:|---------:|-------------:|-----:|
| IPS examples                | 1 / 1          | 113      | -            | 102  |
| IPS examples                | 8 / 8          | 749      | -            | 669  |
| US Core examples            | 1 / 1          | -        | 256          | 250* |
| US Core examples            | 8 / 8          | -        | 1720         | 1719 |
| Synthetic bundle, bundles/s | 1 / 1          | 2.2      | 1.6          | 1.5  |
| Synthetic bundle, bundles/s | 8 / 8          | 12.8     | 8.8          | 7.4-8.4 |

\* pool of 1 without cloning, from the run above.

### Observations

- Adding IPS to a US Core instance costs nothing measurable: US Core alone already brings 20 of
  the 24 packages.
- Adding US Core to an IPS instance does cost: the same IPS examples run about 10 % slower, and
  the same synthetic bundle 35-40 % slower (467 ms against 642 ms for one bundle on an idle
  service), although its resources are validated against the base specification only. The
  instance also needs twice the memory and half as long again to start.
- So the cost follows the amount of loaded definitions, not the profiles a resource is validated
  against. Which part of the validation becomes slower was not investigated.

## Bundle entries on several engines, 2026-12-17

`$validate-bundle` now spreads the entries of a bundle over the engines that are free at that
moment (`validator.bundleParallelism`, by default the whole pool) and gives the extra engines
back as soon as another request waits. Pool of 8 cloned engines, `-XX:-DontCompileHugeMethods`
(`benchmark/run.sh benchmark/results-bundle-parallel.jsonl 8`).

| Bundle of 745 entries | One engine per bundle | Entries on free engines |
|-----------------------|----------------------:|------------------------:|
| 1 client, p50, ms     | 704                   | 131                     |
| 1 client, bundles/s   | 1.4                   | 7.5                     |
| 8 clients, p50, ms    | 949                   | 906                     |
| 8 clients, bundles/s  | 8.4                   | 8.7                     |

Engines used per bundle over the whole run: 8 engines for 183 bundles (the single-client
phase), 1 engine for 170, 2-4 engines for 51 (the 8-client phase).

- A single bundle on an idle service is 5.4 times faster on 8 engines.
- Under full load nothing changes: there are no free engines, and each bundle falls back to one.
- Single resources in the same run: 249 requests/s with one client, 1863 with 8 (1719 in the
  cloned-engines run above; the difference was not investigated).
- The response is identical to that of one engine (integration test
  `validateBundle_onSeveralEngines_givesTheSameResponseAsOnOne`).

## Request JSON read once, 2026-12-17

Before, the JSON of a request was parsed into a tree up to four times before the validator
parsed it once more: to tell a resource from a `Parameters` wrapper, twice to read the resource
type, and once to take the narrative out (after which it was written out again). The last two
happened while the request held an engine. A Bundle was parsed twice as a whole, and every entry
was written out, parsed twice and written out again.

Now a request is read in one streaming pass before an engine is taken: the pass finds the
resource type and the place of the narrative, and the narrative is overwritten with spaces in a
copy of the bytes. A Bundle is split in one pass into slices of its own bytes. A tree is built
only for a `Parameters` body.

Time spent on the JSON of a request outside the validator, one thread, warmed up (a loop in a
unit test, not `run.sh`):

| Input                                         | Before  | After   |
|-----------------------------------------------|---------|---------|
| Resource (274 examples, 13 KB on average)     | 90 µs   | 11 µs   |
| Bundle (10 synthetic records, 1.7 MB average) | 23.5 ms | 2.9 ms  |

Next to the validation itself this is small: about 2 % of the 4.6 ms a resource takes on one
engine, about 3 % of the 700 ms of a Bundle on one engine. Throughput was not measured again:
the difference is well below the spread between two runs of the same build.

Checked on the 274 example resources and the 12,426 entries of the synthetic Bundles: the
validator gives the same 23,380 messages (level, type, path and text) for the input prepared the
old way and the new way.

A side effect: a resource sent on its own is no longer written out again, so the line and column
the validator reports are those of the JSON that was sent, not of a one-line copy of it.

## Planned measurements

- Mixing heavy guides that do not share dependencies (the pair measured above shares most of
  them): find where the extra time goes, e.g. with thread dumps on the synthetic bundle.
- Cloned engines (the default since these measurements): repeat the correctness check with a
  terminology server and with bundles, and run a longer soak test.
