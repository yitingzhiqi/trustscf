package io.github.yitingzhiqi.trustscf.scf.order;

import java.util.EnumSet;
import java.util.Set;

/**
 * Order lifecycle: PLACED → SHIPPED → RECEIVED; PLACED or SHIPPED → CANCELLED. RECEIVED and
 * CANCELLED are final. Only a received order produces a receivable.
 */
public enum OrderStatus {
    PLACED,
    SHIPPED,
    RECEIVED,
    CANCELLED;

    public Set<OrderStatus> allowedNext() {
        return switch (this) {
            case PLACED -> EnumSet.of(SHIPPED, CANCELLED);
            case SHIPPED -> EnumSet.of(RECEIVED, CANCELLED);
            case RECEIVED, CANCELLED -> EnumSet.noneOf(OrderStatus.class);
        };
    }

    public boolean canTransitionTo(OrderStatus next) {
        return allowedNext().contains(next);
    }
}
