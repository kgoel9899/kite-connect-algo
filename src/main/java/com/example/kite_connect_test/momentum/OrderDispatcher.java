package com.example.kite_connect_test.momentum;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Single gate for every order request the momentum strategy makes.
 *
 * <p>Requests wait in a priority queue: stop-loss placement and trailing first, exits next,
 * new entries last. One dispatcher thread takes the most urgent request, waits for the rate
 * limiter, and hands it to a small pool that makes the HTTP call, so a slow Kite response does
 * not hold up the queue. An entry that waited too long is dropped rather than sent late,
 * because a 15-second momentum signal is stale after a couple of seconds.</p>
 */
public final class OrderDispatcher implements AutoCloseable {

    public enum Priority { STOP, EXIT, ENTRY }

    private static final Logger logger = LoggerFactory.getLogger(OrderDispatcher.class);

    private record Task(Priority priority, long seq, long enqueuedAt, long maxAgeMillis,
                        String label, Runnable work, Runnable onDropped) {}

    private final PriorityBlockingQueue<Task> queue = new PriorityBlockingQueue<>(64,
            (a, b) -> a.priority != b.priority ? a.priority.compareTo(b.priority) : Long.compare(a.seq, b.seq));
    private final AtomicLong seq = new AtomicLong();
    private final OrderRateLimiter limiter;
    private final LongSupplier clock;
    private final ExecutorService workers;
    private final Thread dispatcher;
    private volatile boolean running = true;
    private final MomentumStats stats;

    public OrderDispatcher(OrderRateLimiter limiter, int workerThreads, LongSupplier clockMillis) {
        this(limiter, workerThreads, clockMillis, null);
    }

    public OrderDispatcher(OrderRateLimiter limiter, int workerThreads, LongSupplier clockMillis, MomentumStats stats) {
        this.stats = stats;
        this.limiter = limiter;
        this.clock = clockMillis;
        this.workers = Executors.newFixedThreadPool(Math.max(1, workerThreads), named("momentum-order-"));
        this.dispatcher = named("momentum-dispatch-").newThread(this::loop);
        this.dispatcher.start();
    }

    public void submit(Priority priority, String label, Runnable work) {
        submit(priority, label, 0, work, null);
    }

    public void submit(Priority priority, String label, long maxAgeMillis, Runnable work, Runnable onDropped) {
        queue.add(new Task(priority, seq.incrementAndGet(), clock.getAsLong(), maxAgeMillis, label, work, onDropped));
        logger.debug("Order request {} queued ({} priority, {} waiting)", label, priority, queue.size());
    }

    public int queued() {
        return queue.size();
    }

    private void loop() {
        while (running) {
            try {
                Task t = queue.take();
                if (t.maxAgeMillis > 0 && clock.getAsLong() - t.enqueuedAt > t.maxAgeMillis) {
                    logger.warn("Dropping stale order request {} after {} ms in the queue", t.label, clock.getAsLong() - t.enqueuedAt);
                    if (t.onDropped != null) t.onDropped.run();
                    continue;
                }
                long beforeLimit = clock.getAsLong();
                limiter.acquire();
                long dequeuedAt = clock.getAsLong();
                long rateWait = dequeuedAt - beforeLimit;
                long queuedFor = dequeuedAt - t.enqueuedAt;
                if (stats != null) MomentumStats.max(stats.intervalMaxOrderWait, queuedFor);
                if (queuedFor > 1_000) {
                    logger.warn("Order request {} waited {} ms before sending ({} ms of it for the rate limit, {} still queued)",
                            t.label, queuedFor, rateWait, queue.size());
                } else if (rateWait > 0) {
                    logger.info("Order request {} held {} ms by the rate limit", t.label, rateWait);
                }
                workers.execute(() -> {
                    long start = clock.getAsLong();
                    try {
                        t.work.run();
                        logger.debug("Order request {} done: queued {} ms, ran {} ms", t.label, queuedFor, clock.getAsLong() - start);
                    } catch (Throwable e) {
                        logger.error("Order request {} failed after {} ms", t.label, clock.getAsLong() - start, e);
                    }
                });
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Override
    public void close() {
        running = false;
        dispatcher.interrupt();
        workers.shutdown();
    }

    static ThreadFactory named(String prefix) {
        AtomicLong n = new AtomicLong();
        return r -> {
            Thread t = new Thread(r, prefix + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }
}
