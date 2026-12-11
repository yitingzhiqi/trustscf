package io.github.yitingzhiqi.trustscf.scf.events;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

/**
 * A receivable changed state (topic {@link ScfTopics#RECEIVABLE_STATE_CHANGED}, key {@code receivableNo}).
 * The same changes go to the ledger through the outbox; this is the copy for other services.
 *
 * @param schemaVersion payload version, {@value #SCHEMA_VERSION}
 * @param eventId unique per event; consumers deduplicate redeliveries by it
 * @param fromStatus previous status, null when the receivable was just created
 * @param toStatus new status ({@code CREATED}, {@code CONFIRMED}, {@code FINANCED}, {@code SETTLED},
 *     {@code CANCELLED}, as scf-core names them)
 * @param batchNo the order's shipment batch, or null
 */
public record ReceivableStateChangedEvent(
        int schemaVersion,
        String eventId,
        Instant occurredAt,
        String receivableId,
        String receivableNo,
        String orderNo,
        String batchNo,
        String creditorId,
        String debtorId,
        BigDecimal amount,
        String currency,
        LocalDate dueDate,
        String fromStatus,
        String toStatus) {

    public static final int SCHEMA_VERSION = 1;

    public ReceivableStateChangedEvent {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(receivableNo, "receivableNo");
        Objects.requireNonNull(toStatus, "toStatus");
    }
}
