package io.github.yitingzhiqi.trustscf.spike.libs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.spike.libs.messaging.ReceivableEvent;
import io.github.yitingzhiqi.trustscf.spike.libs.messaging.ReceivableEventListener;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;

@SpringBootTest
@Import(TestContainersConfig.class)
class KafkaIT {

    @Autowired
    KafkaTemplate<String, ReceivableEvent> kafka;

    @Autowired
    ReceivableEventListener listener;

    @Test
    void jsonEventRoundTripsAndDuplicateIsProcessedOnce() throws Exception {
        var event = new ReceivableEvent(UUID.randomUUID().toString(), "AR-" + UUID.randomUUID(),
                "CONFIRMED", new BigDecimal("8800.50"), Instant.now().truncatedTo(ChronoUnit.MILLIS));
        var marker = new ReceivableEvent(UUID.randomUUID().toString(), "AR-marker", "CREATED",
                BigDecimal.ONE, Instant.now().truncatedTo(ChronoUnit.MILLIS));

        // Same event twice (simulated redelivery), then a marker so we know both were consumed.
        kafka.send(ReceivableEventListener.TOPIC, event.receivableNo(), event).get();
        kafka.send(ReceivableEventListener.TOPIC, event.receivableNo(), event).get();
        kafka.send(ReceivableEventListener.TOPIC, marker.receivableNo(), marker).get();

        awaitTrue(Duration.ofSeconds(60), () -> listener.processed().contains(marker));

        assertThat(listener.processed()).filteredOn(e -> e.eventId().equals(event.eventId()))
                .as("duplicate delivery must be processed exactly once")
                .containsExactly(event);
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
}
