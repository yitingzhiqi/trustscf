package io.github.yitingzhiqi.trustscf.scf.outbox;

import java.time.Duration;
import java.util.Objects;

/** Exponential backoff {@code initial * 2^(attempt-1)}, capped at {@code max}. No attempt limit (ADR-0006). */
public record OutboxBackoff(Duration initial, Duration max) {

    public OutboxBackoff {
        Objects.requireNonNull(initial, "initial");
        Objects.requireNonNull(max, "max");
        if (!initial.isPositive() || max.compareTo(initial) < 0) {
            throw new IllegalArgumentException("Need 0 < initial <= max");
        }
    }

    /** Delay before the next attempt after {@code attemptsMade} failed attempts (1-based). */
    public Duration after(int attemptsMade) {
        if (attemptsMade < 1) {
            throw new IllegalArgumentException("attemptsMade must be >= 1");
        }
        int shift = Math.min(attemptsMade - 1, 30);
        Duration delay = initial.multipliedBy(1L << shift);
        return delay.compareTo(max) > 0 ? max : delay;
    }
}
