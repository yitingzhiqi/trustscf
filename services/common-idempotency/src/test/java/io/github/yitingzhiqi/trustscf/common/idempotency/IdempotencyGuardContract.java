package io.github.yitingzhiqi.trustscf.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Behaviour every {@link IdempotencyStore} must give {@link IdempotencyGuard}. Run against the
 * in-memory store in {@code make verify} and against real Redis in {@code make test-integration}.
 */
abstract class IdempotencyGuardContract {

    /** Short enough for Redis tests to wait it out, long enough to never expire by accident. */
    static final Duration SHORT_TTL = Duration.ofMillis(300);
    static final Duration LONG_TTL = Duration.ofMinutes(1);

    abstract IdempotencyGuard guard();

    /** Lets {@code duration} pass: a clock jump in memory, a real wait on Redis. */
    abstract void elapse(Duration duration) throws InterruptedException;

    private static String key() {
        return "test:" + UUID.randomUUID();
    }

    @Test
    void firstRequestAcquires() {
        var attempt = guard().begin(key(), LONG_TTL);

        assertThat(attempt.claim()).isEqualTo(IdempotencyGuard.Claim.ACQUIRED);
        assertThat(attempt.token()).startsWith("PROCESSING:");
    }

    @Test
    void duplicateWhileProcessingIsInProgress() {
        var key = key();
        guard().begin(key, LONG_TTL);

        assertThat(guard().begin(key, LONG_TTL).claim()).isEqualTo(IdempotencyGuard.Claim.IN_PROGRESS);
    }

    @Test
    void duplicateAfterCompleteIsDone() {
        var key = key();
        var first = guard().begin(key, LONG_TTL);

        assertThat(guard().complete(key, first.token(), LONG_TTL)).isTrue();
        assertThat(guard().begin(key, LONG_TTL).claim()).isEqualTo(IdempotencyGuard.Claim.DONE);
    }

    @Test
    void concurrentDuplicatesLetExactlyOneThrough() throws Exception {
        var key = key();
        int threads = 16;
        var ready = new CountDownLatch(threads);
        var go = new CountDownLatch(1);
        var acquired = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            var futures = new ArrayList<java.util.concurrent.Future<IdempotencyGuard.Claim>>();
            for (int i = 0; i < threads; i++) {
                Callable<IdempotencyGuard.Claim> task = () -> {
                    ready.countDown();
                    go.await();
                    var claim = guard().begin(key, LONG_TTL).claim();
                    if (claim == IdempotencyGuard.Claim.ACQUIRED) {
                        acquired.incrementAndGet();
                    }
                    return claim;
                };
                futures.add(pool.submit(task));
            }
            ready.await();
            go.countDown();
            for (var future : futures) {
                assertThat(future.get()).isIn(IdempotencyGuard.Claim.ACQUIRED, IdempotencyGuard.Claim.IN_PROGRESS);
            }
        }
        assertThat(acquired).hasValue(1);
    }

    @Test
    void expiredProcessingClaimCanBeTakenOverAndTheLateOwnerCannotComplete() throws InterruptedException {
        var key = key();
        var crashed = guard().begin(key, SHORT_TTL);

        elapse(SHORT_TTL.multipliedBy(2));
        var retry = guard().begin(key, LONG_TTL);

        assertThat(retry.claim()).isEqualTo(IdempotencyGuard.Claim.ACQUIRED);
        assertThat(guard().complete(key, crashed.token(), LONG_TTL)).isFalse();
        assertThat(guard().complete(key, retry.token(), LONG_TTL)).isTrue();
    }

    @Test
    void expiredDoneRecordAcceptsTheKeyAgain() throws InterruptedException {
        var key = key();
        var first = guard().begin(key, LONG_TTL);
        guard().complete(key, first.token(), SHORT_TTL);

        elapse(SHORT_TTL.multipliedBy(2));

        assertThat(guard().begin(key, LONG_TTL).claim()).isEqualTo(IdempotencyGuard.Claim.ACQUIRED);
    }

    @Test
    void onlyTheOwnerCanAbort() {
        var key = key();
        var first = guard().begin(key, LONG_TTL);

        assertThat(guard().abort(key, "PROCESSING:someone-else")).isFalse();
        assertThat(guard().abort(key, first.token())).isTrue();
        assertThat(guard().begin(key, LONG_TTL).claim()).isEqualTo(IdempotencyGuard.Claim.ACQUIRED);
    }

    @Test
    void executeRunsOnceAndRejectsDuplicates() {
        var key = key();
        var runs = new AtomicInteger();

        assertThat(guard().execute(key, LONG_TTL, LONG_TTL, runs::incrementAndGet)).isEqualTo(1);
        assertThatThrownBy(() -> guard().execute(key, LONG_TTL, LONG_TTL, runs::incrementAndGet))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(CommonErrorCode.DUPLICATE_REQUEST));
        assertThat(runs).hasValue(1);
    }

    @Test
    void executeReleasesTheKeyWhenWorkFails() {
        var key = key();

        assertThatThrownBy(() -> guard().execute(key, LONG_TTL, LONG_TTL, () -> {
            throw new IllegalStateException("downstream failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(guard().execute(key, LONG_TTL, LONG_TTL, () -> "retried")).isEqualTo("retried");
    }

    @Test
    void executeReportsInProgressToAConcurrentDuplicate() {
        var key = key();
        guard().begin(key, LONG_TTL);

        assertThatThrownBy(() -> guard().execute(key, LONG_TTL, LONG_TTL, () -> "never"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(CommonErrorCode.REQUEST_IN_PROGRESS));
    }
}
