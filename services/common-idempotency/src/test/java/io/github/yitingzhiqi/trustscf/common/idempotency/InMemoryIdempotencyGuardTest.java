package io.github.yitingzhiqi.trustscf.common.idempotency;

import java.time.Duration;

class InMemoryIdempotencyGuardTest extends IdempotencyGuardContract {

    private final MutableClock clock = new MutableClock();
    private final IdempotencyGuard guard = new IdempotencyGuard(new InMemoryIdempotencyStore(clock), "idem:test:");

    @Override
    IdempotencyGuard guard() {
        return guard;
    }

    @Override
    void elapse(Duration duration) {
        clock.advance(duration);
    }
}
