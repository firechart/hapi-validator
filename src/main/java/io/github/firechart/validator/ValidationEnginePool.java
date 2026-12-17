package io.github.firechart.validator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.model.core.ImplementationGuide;
import org.hl7.fhir.validation.ValidationEngine;

/// A fixed-size pool of independent {@link ValidationEngine} instances.
///
/// Each engine owns its own {@link org.hl7.fhir.standalone.context.SimpleWorkerContext}, so threads
/// that hold different engines never contend on shared locks inside the context — the primary
/// source of throughput degradation under high concurrency with a single shared engine.
///
/// Callers must always release the engine in a {@code finally} block:
/// <pre>{@code
///   var engine = pool.acquire();
///   try { ... }
///   finally { pool.release(engine); }
/// }</pre>
@Slf4j
public class ValidationEnginePool {

    private final BlockingQueue<ValidationEngine> queue;
    private final int size;
    private final Map<String, String> implementationGuides;

    public ValidationEnginePool(List<ValidationEngine> engines) {
        this.size = engines.size();
        this.queue = new ArrayBlockingQueue<>(engines.size());
        this.queue.addAll(engines);
        // All engines load the same packages, so the first one is representative. Read once here,
        // while no engine is in use yet.
        this.implementationGuides = engines.isEmpty() ? Map.of() : readImplementationGuides(engines.getFirst());
    }

    /// The implementation guides loaded into the engines (including the dependencies of the
    /// configured packages), as package id -> versioned canonical URL ({@code url|version}).
    public Map<String, String> implementationGuides() {
        return implementationGuides;
    }

    private static Map<String, String> readImplementationGuides(ValidationEngine engine) {
        var result = new LinkedHashMap<String, String>();
        for (var ig : engine.getContext().fetchResourcesByType(ImplementationGuide.class)) {
            if (ig.getPackageId() == null || ig.getUrl() == null) continue;
            var canonical = ig.getVersion() != null ? ig.getUrl() + "|" + ig.getVersion() : ig.getUrl();
            result.putIfAbsent(ig.getPackageId(), canonical);
        }
        return Map.copyOf(result);
    }

    /// Blocks until an engine is available and returns it.
    public ValidationEngine acquire() throws InterruptedException {
        return queue.take();
    }

    /// Returns an engine to the pool. Must be called exactly once for every successful {@link #acquire()}.
    public void release(ValidationEngine engine) {
        if (!queue.offer(engine)) {
            log.error("Engine pool is full on release — engine lost. Pool size: {}. This is a bug.", size);
        }
    }

    public int size() {
        return size;
    }
}
