package io.github.yitingzhiqi.trustscf.ledger.outbox;

import java.time.Duration;
import java.util.Objects;

/**
 * Exponential backoff: {@code initial * 2^(attempt-1)}, capped at {@code max}. After
 * {@code maxAttempts} failed attempts the message is dead-lettered.
 */
public record RetryPolicy(int maxAttempts, Duration initialBackoff, Duration maxBackoff) {

    public RetryPolicy {
        Objects.requireNonNull(initialBackoff, "initialBackoff");
        Objects.requireNonNull(maxBackoff, "maxBackoff");
        if (maxAttempts < 1 || !initialBackoff.isPositive() || maxBackoff.compareTo(initialBackoff) < 0) {
            throw new IllegalArgumentException("Need maxAttempts >= 1 and 0 < initialBackoff <= maxBackoff");
        }
    }

    /** True when the attempt that just failed was the last one allowed. */
    public boolean exhausted(int attemptsMade) {
        return attemptsMade >= maxAttempts;
    }

    /** Delay before the next attempt, after {@code attemptsMade} failed attempts (1-based). */
    public Duration backoffAfter(int attemptsMade) {
        if (attemptsMade < 1) {
            throw new IllegalArgumentException("attemptsMade must be >= 1");
        }
        // Stop doubling once past the cap; also keeps the shift far from overflow.
        int shift = Math.min(attemptsMade - 1, 30);
        Duration delay = initialBackoff.multipliedBy(1L << shift);
        return delay.compareTo(maxBackoff) > 0 ? maxBackoff : delay;
    }
}
