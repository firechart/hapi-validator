import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/// Closed-loop load generator for the validator service. Single file, no dependencies:
///
///     java benchmark/LoadTest.java <url> <file-or-dir> <concurrency> <warmupSec> <durationSec>
///
/// `concurrency` workers each send one request after another (no think time), cycling through
/// the JSON files of the directory (or the single file). Requests during the warm-up are sent
/// but not measured. Prints one line of JSON with the throughput and latency percentiles. Only
/// answers with status 200 count as requests; the others are errors, listed by status
/// (`error_statuses`, where `exception` is a request that got no answer at all).
public class LoadTest {

    public static void main(String[] args) throws Exception {
        var url = URI.create(args[0]);
        var source = Path.of(args[1]);
        int concurrency = Integer.parseInt(args[2]);
        long warmupNanos = Long.parseLong(args[3]) * 1_000_000_000L;
        long durationNanos = Long.parseLong(args[4]) * 1_000_000_000L;

        List<byte[]> bodies = new ArrayList<>();
        if (Files.isDirectory(source)) {
            try (var paths = Files.list(source)) {
                for (var p : paths.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                    bodies.add(Files.readAllBytes(p));
                }
            }
        } else {
            bodies.add(Files.readAllBytes(source));
        }

        var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        var next = new AtomicInteger();
        var errors = new AtomicLong();
        var errorStatuses = new ConcurrentHashMap<String, AtomicLong>();
        var latencies = new ConcurrentLinkedQueue<Long>();

        long start = System.nanoTime();
        long measureFrom = start + warmupNanos;
        long end = measureFrom + durationNanos;

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < concurrency; i++) {
                executor.submit(() -> {
                    while (System.nanoTime() < end) {
                        var body = bodies.get(Math.floorMod(next.getAndIncrement(), bodies.size()));
                        var request = HttpRequest.newBuilder(url)
                                .header("Content-Type", "application/fhir+json")
                                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                                .build();
                        long t0 = System.nanoTime();
                        String status;
                        try {
                            status = String.valueOf(client.send(request, HttpResponse.BodyHandlers.discarding())
                                    .statusCode());
                        } catch (Exception e) {
                            status = "exception";
                        }
                        long t1 = System.nanoTime();
                        // Count a request if it finished inside the measurement window.
                        if (t1 >= measureFrom && t1 <= end) {
                            if (status.equals("200")) {
                                latencies.add(t1 - t0);
                            } else {
                                errors.incrementAndGet();
                                errorStatuses
                                        .computeIfAbsent(status, k -> new AtomicLong())
                                        .incrementAndGet();
                            }
                        }
                    }
                });
            }
        }

        long[] sorted = latencies.stream().mapToLong(Long::longValue).toArray();
        Arrays.sort(sorted);
        double seconds = durationNanos / 1e9;
        var statuses = new StringBuilder();
        for (var e : new TreeMap<>(errorStatuses).entrySet()) {
            statuses.append(statuses.isEmpty() ? "" : ", ")
                    .append('"')
                    .append(e.getKey())
                    .append("\": ")
                    .append(e.getValue().get());
        }
        System.out.printf(
                java.util.Locale.ROOT,
                "{\"concurrency\": %d, \"requests\": %d, \"errors\": %d, \"error_statuses\": {%s}, \"rps\": %.1f, "
                        + "\"p50_ms\": %.1f, \"p95_ms\": %.1f, \"p99_ms\": %.1f}%n",
                concurrency,
                sorted.length,
                errors.get(),
                statuses,
                sorted.length / seconds,
                percentile(sorted, 0.50),
                percentile(sorted, 0.95),
                percentile(sorted, 0.99));
    }

    private static double percentile(long[] sorted, double p) {
        if (sorted.length == 0) return Double.NaN;
        int index = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(index, sorted.length - 1))] / 1e6;
    }
}
