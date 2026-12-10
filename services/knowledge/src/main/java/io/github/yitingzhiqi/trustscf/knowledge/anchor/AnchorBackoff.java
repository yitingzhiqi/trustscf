package io.github.yitingzhiqi.trustscf.knowledge.anchor;

import java.time.Duration;

/** Exponential backoff: {@code initial * 2^(attempt-1)}, capped at {@code max}. */
record AnchorBackoff(Duration initial, Duration max) {

    Duration after(int attempt) {
        int shift = Math.min(Math.max(attempt - 1, 0), 30);
        Duration delay = initial.multipliedBy(1L << shift);
        return delay.compareTo(max) > 0 ? max : delay;
    }
}
