package io.github.yitingzhiqi.trustscf.spike.libs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.spike.libs.messaging.ReceivableEvent;
import io.github.yitingzhiqi.trustscf.spike.libs.messaging.ReceivableEventListener;
import io.github.yitingzhiqi.trustscf.spike.libs.messaging.ReceivableEventProcessor;
import io.github.yitingzhiqi.trustscf.spike.libs.messaging.RecordingReceivableEventProcessor;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.kafka.core.KafkaTemplate;

@SpringBootTest
@Import({TestContainersConfig.class, KafkaIT.FlakyProcessorConfig.class})
class KafkaIT {

    /** Every record goes to this partition, so the marker is consumed after the events before it. */
    private static final int PARTITION = 0;

    @Autowired
    KafkaTemplate<String, ReceivableEvent> kafka;

    @Autowired
    RecordingReceivableEventProcessor recorder;

    @Autowired
    FlakyProcessor flaky;

    @Test
    void jsonEventRoundTripsAndDuplicateIsProcessedOnce() throws Exception {
        var event = event("CONFIRMED");
        var marker = event("MARKER");

        // Same event twice (simulated redelivery), then a marker so we know both were consumed.
        send(event);
        send(event);
        send(marker);

        awaitTrue(Duration.ofSeconds(60), () -> recorder.processed().contains(marker));

        assertThat(recorder.processed()).filteredOn(e -> e.eventId().equals(event.eventId()))
                .as("duplicate delivery must be processed exactly once")
                .containsExactly(event);
    }

    @Test
    void failedProcessingIsRetriedAndThenProcessedExactlyOnce() throws Exception {
        var event = event("CONFIRMED");
        var marker = event("MARKER");
        flaky.failOnce(event.eventId());

        // First attempt throws after the idempotency key was taken; the key must be released
        // so the retry processes it. A later duplicate must still be skipped.
        send(event);
        send(event);
        send(marker);

        awaitTrue(Duration.ofSeconds(60), () -> recorder.processed().contains(marker));

        assertThat(flaky.failures()).as("the first attempt failed").isEqualTo(1);
        assertThat(recorder.processed()).filteredOn(e -> e.eventId().equals(event.eventId()))
                .as("a failed attempt must not mark the event as processed")
                .containsExactly(event);
    }

    private void send(ReceivableEvent e) throws Exception {
        kafka.send(ReceivableEventListener.TOPIC, PARTITION, e.receivableNo(), e).get();
    }

    private static ReceivableEvent event(String status) {
        return new ReceivableEvent(UUID.randomUUID().toString(), "AR-" + UUID.randomUUID(), status,
                new BigDecimal("8800.50"), Instant.now().truncatedTo(ChronoUnit.MILLIS));
    }

    private static void awaitTrue(Duration timeout, java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Condition not met within " + timeout);
    }

    /** Fails the first attempt for chosen events, then delegates to the recorder. */
    static class FlakyProcessor implements ReceivableEventProcessor {
        private final RecordingReceivableEventProcessor delegate;
        private final Set<String> failOnce = ConcurrentHashMap.newKeySet();
        private final AtomicInteger failures = new AtomicInteger();

        FlakyProcessor(RecordingReceivableEventProcessor delegate) {
            this.delegate = delegate;
        }

        void failOnce(String eventId) {
            failOnce.add(eventId);
        }

        int failures() {
            return failures.get();
        }

        @Override
        public void process(ReceivableEvent event) {
            if (failOnce.remove(event.eventId())) {
                failures.incrementAndGet();
                throw new IllegalStateException("simulated failure for " + event.eventId());
            }
            delegate.process(event);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FlakyProcessorConfig {
        @Bean
        @Primary
        FlakyProcessor flakyProcessor(RecordingReceivableEventProcessor recorder) {
            return new FlakyProcessor(recorder);
        }
    }
}
