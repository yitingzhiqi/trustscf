package io.github.yitingzhiqi.trustscf.scf.financing;

import java.math.BigDecimal;
import java.time.Instant;

public record Financing(long id, long receivableId, String applicationRef, BigDecimal amount, Status status,
        Long currentConfirmationId, Instant createdAt, Instant updatedAt) {

    public enum Status {
        REQUESTED, APPROVED, PENDING_CONFIRMATION, DISBURSED, SETTLED, REJECTED;

        boolean canReject() {
            return this == REQUESTED || this == APPROVED || this == PENDING_CONFIRMATION;
        }
    }

    public static String numberFor(long id) {
        return "FIN-" + id;
    }
}
