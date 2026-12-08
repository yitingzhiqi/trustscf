package io.github.yitingzhiqi.trustscf.spike.libs.messaging;

import java.math.BigDecimal;
import java.time.Instant;

/** State-change event as it travels over Kafka (JSON via Jackson 3). */
public record ReceivableEvent(String eventId, String receivableNo, String status, BigDecimal amount, Instant occurredAt) {
}
