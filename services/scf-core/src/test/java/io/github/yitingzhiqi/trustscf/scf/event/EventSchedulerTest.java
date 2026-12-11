package io.github.yitingzhiqi.trustscf.scf.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class EventSchedulerTest {

    @Test
    void dispatchesOnItsOwnThreadSoABlockedSendHoldsUpNothingElse() throws Exception {
        // A send stuck on an unreachable broker: the dispatcher blocks until released.
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var thread = new AtomicReference<String>();
        EventDispatcher dispatcher = mock(EventDispatcher.class);
        when(dispatcher.dispatchDue(anyInt())).thenAnswer(call -> {
            thread.set(Thread.currentThread().getName());
            entered.countDown();
            release.await();
            return 0;
        });
        var scheduler = new EventScheduler(dispatcher, 50, Duration.ofMillis(10));

        scheduler.start();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(thread.get()).isEqualTo(EventScheduler.THREAD_NAME);
            assertThat(scheduler.isRunning()).isTrue();
        } finally {
            scheduler.stop(); // interrupts the blocked call
        }
        assertThat(scheduler.isRunning()).isFalse();
    }

    @Test
    void aFailedRunIsLoggedAndTheWorkerSurvives() {
        EventDispatcher dispatcher = mock(EventDispatcher.class);
        when(dispatcher.dispatchDue(anyInt())).thenThrow(new IllegalStateException("database down")).thenReturn(0);
        var scheduler = new EventScheduler(dispatcher, 50, Duration.ofSeconds(1));

        scheduler.run();
        scheduler.run();
    }
}
