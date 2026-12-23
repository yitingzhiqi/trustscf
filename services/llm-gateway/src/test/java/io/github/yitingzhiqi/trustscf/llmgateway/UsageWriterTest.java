package io.github.yitingzhiqi.trustscf.llmgateway;

import static io.github.yitingzhiqi.trustscf.llmgateway.UsageSpoolTest.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataIntegrityViolationException;

class UsageWriterTest {

    static final UsageWriter.Timing FAST =
            new UsageWriter.Timing(Duration.ofMillis(5), Duration.ofMillis(20), Duration.ofMillis(300));
    private static final Consumer<UsageRecord> UP = row -> { };
    private static final Consumer<UsageRecord> DOWN = row -> {
        throw new IllegalStateException("synthetic outage");
    };

    @TempDir
    Path directory;

    private final Store store = new Store();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @Test
    void writesDirectlyWhileMysqlWorks() {
        try (var spool = new UsageSpool(directory, 100_000); var writer = writer(spool, 100, FAST)) {
            write(writer, 0, 20);
            await().untilAsserted(() -> assertThat(store.ids()).hasSize(20));
        }
        assertThat(store.ids()).isEqualTo(ids(0, 20));
        assertThat(meters.counter("llm.gateway.usage.spooled").count()).isZero();
        assertThat(dropped()).isZero();
    }

    @Test
    void writesEveryRowOfAnOutageOnceAfterRecovery() {
        store.behaviour = DOWN;
        try (var spool = new UsageSpool(directory, 100_000); var writer = writer(spool, 100, FAST)) {
            write(writer, 0, 50);
            await().untilAsserted(() -> assertThat(spool.rows()).isEqualTo(50));
            assertThat(meters.get("llm.gateway.usage.spool.rows").gauge().value()).isEqualTo(50);
            store.behaviour = UP;
            write(writer, 50, 60);
            await().untilAsserted(() -> assertThat(store.ids()).hasSize(60));
            await().untilAsserted(() -> assertThat(spool.rows()).isZero());
        }
        assertThat(store.ids()).containsExactlyInAnyOrderElementsOf(ids(0, 60));
        assertThat(dropped()).isZero();
    }

    @Test
    void triesOneRowPerIntervalWhileMysqlIsDown() {
        var attempts = new AtomicInteger();
        store.behaviour = row -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("synthetic outage");
        };
        var slow = new UsageWriter.Timing(Duration.ofMinutes(1), Duration.ofMinutes(1), Duration.ofMillis(300));
        try (var spool = new UsageSpool(directory, 100_000); var writer = writer(spool, 100, slow)) {
            write(writer, 0, 50);
            await().untilAsserted(() -> assertThat(spool.rows()).isEqualTo(50));
            assertThat(attempts).hasValue(1);
        }
    }

    @Test
    void backoffDoublesUpToTheMaximum() {
        assertThat(IntStream.of(1, 2, 3, 6, 7, 1000).mapToObj(UsageWriter.Timing.DEFAULT::delayNanos)
                .map(nanos -> Duration.ofNanos(nanos).toSeconds())).containsExactly(1L, 2L, 4L, 32L, 60L, 60L);
    }

    @Test
    void aFullQueueSpillsToTheSpoolWithoutWaiting() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        store.behaviour = row -> {
            entered.countDown();
            awaitUninterruptibly(release);
        };
        try (var spool = new UsageSpool(directory, 100_000); var writer = writer(spool, 1, FAST)) {
            write(writer, 0, 1);
            entered.await();
            write(writer, 1, 10);
            assertThat(spool.rows()).isEqualTo(8);
            release.countDown();
            await().untilAsserted(() -> assertThat(store.ids()).hasSize(10));
        }
        assertThat(store.ids()).containsExactlyInAnyOrderElementsOf(ids(0, 10));
        assertThat(dropped()).isZero();
    }

    @Test
    void aRowThatDoesNotFitTheTableIsDroppedAndDoesNotBlockOthers() {
        store.behaviour = DOWN;
        try (var spool = new UsageSpool(directory, 100_000); var writer = writer(spool, 100, FAST)) {
            write(writer, 0, 3);
            await().untilAsserted(() -> assertThat(spool.rows()).isEqualTo(3));
            store.behaviour = row -> {
                if (row.requestId().equals("r1")) {
                    throw new DataIntegrityViolationException("synthetic");
                }
            };
            await().untilAsserted(() -> assertThat(spool.rows()).isZero());
        }
        assertThat(store.ids()).containsExactlyInAnyOrder("r0", "r2");
        assertThat(dropped("rejected")).isEqualTo(1);
    }

    @Test
    void countsRowsDroppedWhenTheSpoolIsFull() {
        store.behaviour = DOWN;
        long stored;
        try (var spool = new UsageSpool(directory, 2_000); var writer = writer(spool, 100, FAST)) {
            write(writer, 0, 20);
            await().untilAsserted(() -> assertThat(spool.rows() + dropped("spool_full")).isEqualTo(20));
            stored = spool.rows();
            store.behaviour = UP;
            await().untilAsserted(() -> assertThat(spool.rows()).isZero());
        }
        assertThat(store.ids()).hasSize((int) stored);
        assertThat(dropped("spool_full")).isEqualTo(20 - stored).isPositive();
    }

    @Test
    void currentRowsAreStillTriedWhenTheSpoolCannotStoreAnything() {
        store.behaviour = DOWN;
        try (var spool = new UsageSpool(directory, 1); var writer = writer(spool, 100, FAST)) {
            write(writer, 0, 1);
            await().untilAsserted(() -> assertThat(dropped("spool_full")).isEqualTo(1));
            store.behaviour = UP;
            await().untilAsserted(() -> {
                write(writer, 1, 2);
                assertThat(store.ids()).contains("r1");
            });
        }
    }

    @Test
    void shutdownDuringAnOutageKeepsRowsForTheNextStart() {
        store.behaviour = DOWN;
        try (var spool = new UsageSpool(directory, 100_000); var writer = writer(spool, 100, FAST)) {
            write(writer, 0, 30);
        }
        store.behaviour = UP;
        try (var spool = new UsageSpool(directory, 100_000); var writer = writer(spool, 100, FAST)) {
            write(writer, 30, 31);
            await().untilAsserted(() -> assertThat(store.ids()).hasSize(31));
            await().untilAsserted(() -> assertThat(spool.rows()).isZero());
        }
        assertThat(store.ids()).containsExactlyInAnyOrderElementsOf(ids(0, 31));
        assertThat(dropped()).isZero();
    }

    @Test
    void shutdownKeepsRowsWhenTheConnectionHangs() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        store.behaviour = row -> {
            entered.countDown();
            awaitUninterruptibly(release);
            throw new IllegalStateException("synthetic timeout");
        };
        try (var spool = new UsageSpool(directory, 100_000); var writer = writer(spool, 100, FAST)) {
            write(writer, 0, 5);
            entered.await();
        } finally {
            release.countDown();
        }
        try (var spool = new UsageSpool(directory, 100_000)) {
            assertThat(UsageSpoolTest.drain(spool)).extracting(UsageRecord::requestId)
                    .containsExactlyInAnyOrderElementsOf(ids(0, 5));
        }
        assertThat(dropped()).isZero();
    }

    @Test
    void anInterruptedWaitForAConnectionStillReachesTheSpool() throws Exception {
        var entered = new CountDownLatch(1);
        store.behaviour = row -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException error) {
                // HikariCP restores the flag before it throws.
                Thread.currentThread().interrupt();
                throw new IllegalStateException(error);
            }
        };
        try (var spool = new UsageSpool(directory, 100_000); var writer = writer(spool, 100, FAST)) {
            write(writer, 0, 5);
            entered.await();
        }
        try (var spool = new UsageSpool(directory, 100_000)) {
            assertThat(spool.rows()).isEqualTo(5);
        }
        assertThat(dropped()).isZero();
    }

    private UsageWriter writer(UsageSpool spool, int capacity, UsageWriter.Timing timing) {
        return new UsageWriter(store, spool, capacity, timing, meters);
    }

    private static void write(UsageWriter writer, int from, int to) {
        ids(from, to).forEach(id -> writer.write(row(id)));
    }

    private static List<String> ids(int from, int to) {
        return IntStream.range(from, to).mapToObj(id -> "r" + id).toList();
    }

    private double dropped(String reason) {
        return meters.get("llm.gateway.usage.dropped").tag("reason", reason).counter().count();
    }

    private double dropped() {
        return meters.get("llm.gateway.usage.dropped").counters().stream().mapToDouble(counter -> counter.count()).sum();
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException error) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class Store implements UsageStore {
        private final List<UsageRecord> rows = new CopyOnWriteArrayList<>();
        private volatile Consumer<UsageRecord> behaviour = UP;

        @Override
        public void insert(UsageRecord row) {
            behaviour.accept(row);
            // The table ignores a second row with the same primary key.
            if (!ids().contains(row.requestId())) {
                rows.add(row);
            }
        }

        @Override
        public List<OperationsController.CacheItem> summarizeCache(LocalDate from, LocalDate to) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Summary> summarize(LocalDate from, LocalDate to, String callerId) {
            throw new UnsupportedOperationException();
        }

        List<String> ids() {
            return rows.stream().map(UsageRecord::requestId).toList();
        }
    }
}
