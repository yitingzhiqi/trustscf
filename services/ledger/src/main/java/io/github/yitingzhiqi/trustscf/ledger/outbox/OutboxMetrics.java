package io.github.yitingzhiqi.trustscf.ledger.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class OutboxMetrics {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);

    private final Duration interval;
    private final List<Runnable> refreshers = new ArrayList<>();
    // A slow database query must not delay the delivery schedulers.
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("ledger-outbox-metrics").factory());

    OutboxMetrics(MeterRegistry meters, Clock clock, LedgerMessageRepository messages,
            @Value("${trustscf.ledger.outbox.gauge-refresh-interval:15s}") Duration interval) {
        this.interval = interval;
        var messagesGauge = new Backlog(meters, "ledger-chain");
        refreshers.add(() -> messagesGauge.refresh(clock, () -> {
            var result = messages.pendingBacklog();
            return new Pending(result.count(), result.oldestCreatedAt());
        }));
    }

    @PostConstruct
    void start() {
        for (Runnable refresher : refreshers) {
            scheduler.scheduleWithFixedDelay(refresher, 0, interval.toNanos(), TimeUnit.NANOSECONDS);
        }
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }

    void refresh() {
        refreshers.forEach(Runnable::run);
    }

    private record Pending(long count, Instant oldestCreatedAt) {
    }

    private static final class Backlog {

        private final String name;
        private final AtomicLong count = new AtomicLong();
        private final AtomicLong age = new AtomicLong();

        Backlog(MeterRegistry meters, String name) {
            this.name = name;
            Gauge.builder("trustscf.outbox.pending", count, AtomicLong::get).tag("outbox", name).register(meters);
            Gauge.builder("trustscf.outbox.oldest.age.seconds", age, AtomicLong::get)
                    .tag("outbox", name).register(meters);
        }

        void refresh(Clock clock, Supplier<Pending> query) {
            try {
                Pending result = query.get();
                long seconds = result.oldestCreatedAt() == null ? 0
                        : Math.max(0, Duration.between(result.oldestCreatedAt(), clock.instant()).getSeconds());
                count.set(result.count());
                age.set(seconds);
            } catch (RuntimeException error) {
                log.atWarn().addKeyValue("event", "outbox_gauge_refresh_failed").addKeyValue("outbox", name)
                        .addKeyValue("errorType", error.getClass().getSimpleName()).log("Outbox metrics refresh failed");
            }
        }
    }
}
