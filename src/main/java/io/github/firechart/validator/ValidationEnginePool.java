package io.github.firechart.validator;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.hl7.fhir.model.core.ImplementationGuide;
import org.hl7.fhir.validation.ValidationEngine;

/// A fixed-size pool of independent {@link ValidationEngine} instances.
///
/// Each engine owns its own {@link org.hl7.fhir.standalone.context.SimpleWorkerContext}, so threads
/// that hold different engines never contend on shared locks inside the context — the primary
/// source of throughput degradation under high concurrency with a single shared engine.
///
/// The pool protects the service from overload in two steps:
///  - {@link #admit()} limits the requests that are inside the service at the same time - being
///    validated or waiting for an engine. It never blocks, so it can (and should) be called before
///    the request body is read into memory;
///  - {@link #acquire()} waits for a free engine, but no longer than the acquire timeout.
/// Both report overload with a {@link PoolBusyException}.
///
/// Callers must always release the engine in a {@code finally} block:
/// <pre>{@code
///   try (var admission = pool.admit()) {
///     var engine = pool.acquire();
///     try { ... }
///     finally { pool.release(engine); }
///   }
/// }</pre>
@Slf4j
public class ValidationEnginePool {

    private final BlockingQueue<ValidationEngine> queue;
    private final int size;
    private final Map<String, String> implementationGuides;
    private final int queueSize;
    private final Duration acquireTimeout;
    private final Semaphore admissions;
    private final List<ValidationEngine> engines;
    private final java.util.concurrent.atomic.AtomicInteger waiting = new java.util.concurrent.atomic.AtomicInteger();

    /// The default number of requests that may wait for an engine, per engine.
    public static final int DEFAULT_QUEUE_PER_ENGINE = 8;

    public static final Duration DEFAULT_ACQUIRE_TIMEOUT = Duration.ofSeconds(30);

    /// A request that leaves the service; closing it frees the place for another request.
    public interface Admission extends AutoCloseable {
        @Override
        void close();
    }

    public ValidationEnginePool(List<ValidationEngine> engines) {
        this(engines, engines.size() * DEFAULT_QUEUE_PER_ENGINE, DEFAULT_ACQUIRE_TIMEOUT);
    }

    /// @param queueSize how many requests may wait for an engine, in addition to those being validated
    /// @param acquireTimeout how long a request may wait for an engine
    public ValidationEnginePool(List<ValidationEngine> engines, int queueSize, Duration acquireTimeout) {
        this.queueSize = Math.max(0, queueSize);
        this.acquireTimeout = acquireTimeout;
        this.admissions = new Semaphore(engines.size() + this.queueSize);
        this.size = engines.size();
        this.engines = List.copyOf(engines);
        this.queue = new ArrayBlockingQueue<>(Math.max(1, engines.size()));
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

    /// Lets a request in, or rejects it at once when all engines are busy and the queue is full.
    ///
    /// @throws PoolBusyException if the request cannot be taken
    public Admission admit() {
        if (!admissions.tryAcquire()) {
            throw new PoolBusyException(
                    PoolBusyException.QUEUE_FULL,
                    "The service is overloaded: all " + size + " validation engine(s) are busy and " + queueSize
                            + " request(s) are already waiting.");
        }
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) {
                admissions.release();
            }
        };
    }

    /// Waits until an engine is available and returns it.
    ///
    /// @throws PoolBusyException if no engine became free within the acquire timeout
    public ValidationEngine acquire() throws InterruptedException {
        var engine = queue.poll();
        if (engine == null) {
            waiting.incrementAndGet();
            try {
                engine = queue.poll(acquireTimeout.toMillis(), TimeUnit.MILLISECONDS);
            } finally {
                waiting.decrementAndGet();
            }
        }
        if (engine == null) {
            throw new PoolBusyException(
                    PoolBusyException.ACQUIRE_TIMEOUT,
                    "The service is overloaded: no validation engine became free within " + acquireTimeout.toMillis()
                            + " ms.");
        }
        return engine;
    }

    /// Returns an engine if one is free right now, otherwise {@code null}. Never waits. For work that
    /// can use more engines but does not need them (see {@link FhirValidator#validateBundle}).
    public ValidationEngine tryAcquire() {
        return queue.poll();
    }

    /// Whether a request is waiting for an engine at this moment.
    public boolean hasWaiters() {
        return waiting.get() > 0;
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

    /// How many requests may wait for an engine.
    public int queueSize() {
        return queueSize;
    }

    /// Engines that are free at this moment.
    public int idle() {
        return queue.size();
    }

    /// Requests that wait for an engine at this moment.
    public int waiting() {
        return waiting.get();
    }

    /// Requests inside the service at this moment: validated or waiting.
    public int admitted() {
        return size + queueSize - admissions.availablePermits();
    }

    /// All engines of the pool, busy ones included. For setup only: an engine may be used for
    /// validation only between {@link #acquire()} and {@link #release}.
    public List<ValidationEngine> engines() {
        return engines;
    }
}
