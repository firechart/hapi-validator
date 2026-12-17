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

## Version 0.1.0, 2026-12-17

All of the above together, as released: cloned engines, bundle entries on free engines, the
request JSON read once, the narrative left out. Same machine and settings, with
`-XX:-DontCompileHugeMethods`, no terminology server
(`benchmark/run.sh benchmark/results-v0.1.0.jsonl 1 4 8 12`; pools 4 and 8 were run twice, the
second run is in `results-v0.1.0-run2.jsonl`).

### Startup and memory

| Pool size | Startup, s | Heap used, MB |
|----------:|-----------:|--------------:|
| 1         | 27         | 791           |
| 4         | 34-36      | 847-860       |
| 8         | 33         | 921-929       |
| 12        | 34         | 999           |

### Single resources

| Pool size | Clients | Requests/s  | p50, ms | p95, ms   | p99, ms   |
|----------:|--------:|------------:|--------:|----------:|----------:|
| 1         | 1       | 197         | 3.7     | 11.9      | 35.6      |
| 1         | 2       | 267         | 5.0     | 19.5      | 59.5      |
| 4         | 1       | 200 / 226   | 3.3-3.6 | 9.7-11.8  | 27.4-33.8 |
| 4         | 4       | 792 / 948   | 2.9-3.6 | 9.8-12.1  | 28.9-35.9 |
| 4         | 8       | 870 / 1022  | 6.0-6.9 | 16.3-19.3 | 35.3-45.3 |
| 8         | 1       | 235 / 214   | 3.1-3.4 | 9.7-11.7  | 27.4-32.7 |
| 8         | 8       | 1451 / 1520 | 3.6-3.8 | 13.1-13.5 | 39.4-41.2 |
| 8         | 16      | 1620 / 1651 | 7.5-7.7 | 18.7-19.1 | 48.2-49.6 |
| 12        | 1       | 184         | 4.1     | 12.3      | 33.7      |
| 12        | 12      | 2108        | 3.9     | 13.9      | 41.9      |
| 12        | 24      | 2287        | 8.2     | 19.9      | 50.4      |

### Bundles

| Pool size | Clients | Bundles/s | Entries/s   | p50, ms     | p95, ms     |
|----------:|--------:|----------:|------------:|------------:|------------:|
| 1         | 1       | 1.3       | 970         | 816         | 913         |
| 4         | 1       | 3.5 / 3.3 | 2610 / 2460 | 286 / 298   | 329 / 393   |
| 4         | 4       | 3.8 / 3.3 | 2830 / 2460 | 1079 / 1174 | 1176 / 1503 |
| 8         | 1       | 6.0 / 6.4 | 4470 / 4770 | 168 / 155   | 192 / 178   |
| 8         | 8       | 6.7 / 7.0 | 4990 / 5220 | 1238 / 1148 | 1292 / 1235 |
| 12        | 1       | 8.3       | 6180        | 118         | 139         |
| 12        | 12      | 9.9       | 7380        | 1203        | 1309        |

### One implementation guide per instance, again

Pool of 8, 8 clients (`results-v0.1.0-ig-*.jsonl`; the US Core instance was run twice):

| Load                        | IPS only | US Core only | Both                    |
|-----------------------------|---------:|-------------:|------------------------:|
| IPS examples, requests/s    | 720      | -            | 739                     |
| US Core examples, requests/s | -       | 1907 / 1868  | 1451 / 1520             |
| Synthetic bundle, bundles/s | 10.2     | 8.8 / 6.9    | 6.7 / 7.0 / 8.8         |
| Synthetic bundle alone, p50, ms | 114  | 124 / 157    | 168 / 155 / 128         |
| Heap, MB                    | 474      | 891 / 882    | 921 / 929 / 920         |
| Startup, s                  | 20       | 31 / 33      | 33 / 33 / 27            |

### Old build against new build

The pool of 8 gave 1451-1520 requests/s here and 1719-1863 in the runs above, so the build before
the last two changes (`39c7277`: the request JSON parsed several times, `remove-text`) was
measured again on the same day, in turns with the current one, pool of 8:

| Build   | 1 client, requests/s | 8 clients   | 16 clients  | Bundle alone, p50, ms | 8 bundles, bundles/s |
|---------|---------------------:|------------:|------------:|----------------------:|---------------------:|
| Before  | 173 / 210            | 1425 / 1474 | 1685 / 1518 | 184 / 177             | 6.4 / 6.4            |
| Current | 202 / 208            | 1491 / 1493 | 1624 / 1631 | 170 / 170             | 6.6 / 6.7            |

### Observations

- The current build is not slower than the one before it; bundles are about 4 % faster, which
  fits the time saved on the JSON (see above). The lower numbers of this section against the
  earlier ones are therefore not a regression of the code. Both builds were slower on this day
  than the same configuration earlier the same day (1425-1520 against 1719-1863 requests/s with
  8 engines). The reason was not found; other work went on on the machine during these runs.
- Numbers of one configuration differ by up to 20 % between two runs (792 and 948 requests/s
  with 4 engines; 6.7 and 8.8 bundles/s with 8). A difference smaller than that says nothing.
- Scaling against one client on one engine (197 requests/s): 4.0-4.8x with 4 engines, 7.4-7.7x
  with 8, 10.7x with 12.
- A bundle alone on an idle service: 816 ms on one engine, about 290 ms on 4, 155-168 ms on 8,
  118 ms on 12. Under full load the bundle rate hardly grows with the clients, as the engines
  are all busy either way.
- One guide per instance: two results of the earlier section were not reproduced. The IPS
  examples are as fast with both guides as with IPS alone (739 against 720; it was 669 against
  749). The US Core examples are about 20 % slower with both guides than with US Core alone
  (1451-1520 against 1868-1907, two runs each; it was 1719 against 1720). The bundle rates of
  "US Core only" and "both" overlap. What holds in both series: the IPS-only instance is the
  fastest on the bundle and needs half the memory and two thirds of the startup time.

## A second machine with 8 vCPU, 2026-12-17

The released image (0.1.0, default configuration: both guides, pool of 8) on a server with
8 vCPU and 16 GB of RAM, loaded over the local network from the machine of the other
measurements (`results-v0.1.0-remote-8vcpu.jsonl`). The processor of that server is not known.

The network had to be taken out of the picture first. The link carried about 8-10 MB/s, and the
US Core examples are 14.7 KB on average, so with them the link is full at 500-700 requests/s,
well below what the server can do. The comparison is therefore made with the 60 smallest US
Core examples (1.9 KB on average, 35 of them Observations), on both machines
(`BENCH_RESOURCES`, `results-v0.1.0-local-small.jsonl`).

| Small resources, pool of 8 | 12 cores / 24 threads, local client | 8 vCPU, client over the network |
|----------------------------|------------------------------------:|--------------------------------:|
| 1 client, requests/s       | 390                                 | 143                             |
| 1 client, p50, ms          | 2.5                                 | 4.8                             |
| 8 clients, requests/s      | 2772                                | 1310                            |
| 16 clients, requests/s     | 3016                                | 2090                            |
| 32 clients, requests/s     | -                                   | 2616                            |
| 64 clients, requests/s     | -                                   | 2632                            |
| 16 / 32 clients, p50, ms   | 5.1                                 | 11.4                            |
| 16 / 64 clients, p99, ms   | 9.5                                 | 102                             |

Other loads on the 8 vCPU server, for the record; both are limited by the network, not by the
server:

| Load                              | Result                          |
|-----------------------------------|---------------------------------|
| US Core examples, 8 / 32 clients  | 527 / 692 requests/s            |
| Bundle of 745 entries, 1 client   | 3.3 bundles/s, p50 303 ms       |
| Bundle of 745 entries, 8 clients  | 6.8 bundles/s, p50 1115 ms      |

### Observations

- The 8 vCPU server levels off at about 2630 requests/s (32 and 64 clients give the same). That
  is 5.5 MB/s of requests, below what the link carried, so this limit is the server's.
- Per engine the two machines are close: 329 requests/s per vCPU there, 377 per engine here
  (3016 / 8), which makes the server 87 % of this machine per engine. The comparison favours
  this machine: its 8 engines have 12 cores, with 4 left for HTTP, garbage collection and the
  load generator, while the server runs 8 engines and everything else on 8 vCPU.
- With one client the server needs about 2 ms more per request (4.8 against 2.5 ms), which is
  the network round trip (ping 2-14 ms at the time). It takes 32 clients to load 8 engines over
  the network, against 8-16 locally: a client waits for the network most of the time.
- Throughput depends on the resources far more than on the machine: the same instance here does
  about 1500 requests/s with all US Core examples and 2800-3000 with the smallest ones.
- The bundle results say little about the server. One bundle of 1 MB takes about 100 ms to
  upload at that link speed, and 6.8 bundles/s is 7 MB/s, about what the link carried.

## Planned measurements

- Mixing heavy guides that do not share dependencies (the pair measured above shares most of
  them): find where the extra time goes, e.g. with thread dumps on the synthetic bundle.
- Cloned engines (the default since these measurements): repeat the correctness check with a
  terminology server and with bundles, and run a longer soak test.
