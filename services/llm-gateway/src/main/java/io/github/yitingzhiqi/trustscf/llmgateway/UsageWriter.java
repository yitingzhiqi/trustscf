package io.github.yitingzhiqi.trustscf.llmgateway;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * Writes usage rows to MySQL on one thread, so that billing never slows down or fails a model call.
 *
 * <p>Rows that cannot be written now, because MySQL fails or the queue is full, go to the {@link UsageSpool} and are
 * written later. While MySQL is down only one spooled row per backoff interval is tried.
 */
final class UsageWriter implements AutoCloseable {

    /** Retry delays double from {@code first} up to {@code max}; {@code drain} bounds the work done on shutdown. */
    record Timing(Duration first, Duration max, Duration drain) {

        static final Timing DEFAULT = new Timing(Duration.ofSeconds(1), Duration.ofMinutes(1), Duration.ofSeconds(10));

        long delayNanos(int failures) {
            long delay = first.toNanos();
            for (int doubled = 1; doubled < failures && delay < max.toNanos(); doubled++) {
                delay *= 2;
            }
            return Math.min(delay, max.toNanos());
        }
    }

    private static final Logger log = LoggerFactory.getLogger(UsageWriter.class);
    private static final long IDLE_MILLIS = 200;

    private final UsageStore store;
    private final UsageSpool spool;
    private final Timing timing;
    private final BlockingQueue<UsageRecord> queue;
    private final Counter spooled;
    private final Counter spoolFull;
    private final Counter spoolFailed;
    private final Counter rejected;
    private final Counter unreadable;
    private final Thread thread;

    private volatile boolean closing;
    private volatile boolean abandoned;
    private volatile UsageRecord inFlight;

    // Used by the writer thread only.
    private int failures;
    private long retryAt;
    private boolean spoolPaused;
    private long spoolRetryAt;

    UsageWriter(UsageStore store, UsageSpool spool, int capacity, Timing timing, MeterRegistry meters) {
        this.store = store;
        this.spool = spool;
        this.timing = timing;
        queue = new ArrayBlockingQueue<>(capacity);
        spooled = meters.counter("llm.gateway.usage.spooled");
        // Registered up front: an alert on increase() needs the zero before the first drop.
        spoolFull = dropped(meters, "spool_full");
        spoolFailed = dropped(meters, "spool_failed");
        rejected = dropped(meters, "rejected");
        unreadable = dropped(meters, "unreadable");
        Gauge.builder("llm.gateway.usage.spool.rows", spool, UsageSpool::rows).register(meters);
        thread = Thread.ofPlatform().name("llm-usage-writer").daemon().start(this::run);
    }

    /** Called on the request thread; neither waits for MySQL nor throws. */
    void write(UsageRecord row) {
        if (closing || !queue.offer(row)) {
            spool(row);
        } else if (closing && queue.remove(row)) {
            // close() started in between and may already have emptied the queue.
            spool(row);
        }
    }

    @Override
    public void close() {
        closing = true;
        try {
            if (!thread.join(timing.drain())) {
                // Stops a wait for a connection. The writer then moves what is left to the spool itself.
                thread.interrupt();
                if (!thread.join(Duration.ofSeconds(1))) {
                    abandoned = true;
                    UsageRecord stuck = inFlight;
                    if (stuck != null) {
                        spool(stuck);
                    }
                }
            }
        } catch (InterruptedException error) {
            abandoned = true;
            Thread.currentThread().interrupt();
        }
        for (UsageRecord row = queue.poll(); row != null; row = queue.poll()) {
            spool(row);
        }
    }

    private void run() {
        while (!abandoned && !(closing && queue.isEmpty())) {
            try {
                boolean replay = !closing && spoolReadable() && retryDue();
                UsageRecord row = queue.poll(replay ? 0 : IDLE_MILLIS, TimeUnit.MILLISECONDS);
                if (row != null) {
                    inFlight = row;
                    writeOrSpool(row);
                    inFlight = null;
                }
                // One old row per new row, so a backlog does not hold up current requests.
                if (replay && retryDue()) {
                    replayOne();
                }
            } catch (InterruptedException error) {
                return;
            } catch (RuntimeException error) {
                failed(error);
            }
        }
    }

    private void writeOrSpool(UsageRecord row) {
        // While MySQL is down the spooled rows do the probing and new rows do not wait for it.
        boolean waiting = failures > 0 && (spoolReadable() || !retryDue());
        if ((waiting || !insert(row)) && !abandoned) {
            spool(row);
        }
    }

    private void replayOne() {
        UsageSpool.Entry entry;
        try {
            entry = spool.peek();
        } catch (UncheckedIOException error) {
            // A disk problem, not a MySQL one: current rows are still written.
            spoolPaused = true;
            spoolRetryAt = System.nanoTime() + timing.max().toNanos();
            log.atWarn().addKeyValue("event", "usage_spool_failed")
                    .addKeyValue("exception", error.getCause().getClass().getSimpleName())
                    .log("LLM gateway usage spool read failed");
            return;
        }
        spoolPaused = false;
        if (entry == null) {
            return;
        }
        if (entry.row() == null) {
            drop(unreadable, "unreadable", null);
        } else if (!insert(entry.row())) {
            return;
        }
        spool.remove();
    }

    /** Returns false when the row should be tried again later. */
    private boolean insert(UsageRecord row) {
        try {
            store.insert(row);
        } catch (DataIntegrityViolationException error) {
            // The data itself does not fit the table. Trying again would block every row behind it.
            drop(rejected, "rejected", row);
        } catch (RuntimeException error) {
            failed(error);
            return false;
        }
        if (failures > 0) {
            failures = 0;
            log.atInfo().addKeyValue("event", "usage_store_recovered").addKeyValue("spooledRows", spool.rows())
                    .log("LLM gateway usage writes work again");
        }
        return true;
    }

    private void failed(RuntimeException error) {
        long delay = timing.delayNanos(++failures);
        retryAt = System.nanoTime() + delay;
        log.atWarn().addKeyValue("event", "usage_record_failed")
                .addKeyValue("exception", error.getClass().getSimpleName())
                .addKeyValue("retryInMs", TimeUnit.NANOSECONDS.toMillis(delay))
                .log("LLM gateway usage write failed");
    }

    private boolean retryDue() {
        return failures == 0 || System.nanoTime() - retryAt >= 0;
    }

    private boolean spoolReadable() {
        return spool.rows() > 0 && (!spoolPaused || System.nanoTime() - spoolRetryAt >= 0);
    }

    private void spool(UsageRecord row) {
        switch (spool.append(row)) {
            case STORED -> spooled.increment();
            case FULL -> drop(spoolFull, "spool_full", row);
            case FAILED -> drop(spoolFailed, "spool_failed", row);
        }
    }

    private static Counter dropped(MeterRegistry meters, String reason) {
        return meters.counter("llm.gateway.usage.dropped", "reason", reason);
    }

    // The request completion log carries the same usageRecordId with the tokens and cost.
    private static void drop(Counter counter, String reason, UsageRecord row) {
        counter.increment();
        log.atWarn().addKeyValue("event", "usage_dropped").addKeyValue("reason", reason)
                .addKeyValue("usageRecordId", row == null ? null : row.requestId())
                .log("LLM gateway usage record dropped");
    }
}
