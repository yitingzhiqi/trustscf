package io.github.yitingzhiqi.trustscf.spike.ledger.inmemory;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.spike.ledger.LedgerServiceContract;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerService;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.RequestId;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.StateChangeRequest;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.StateMismatchException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class InMemoryLedgerServiceTest extends LedgerServiceContract {

    @Override
    protected LedgerService createLedger() {
        return new InMemoryLedgerService();
    }

    @Test
    void concurrentWritersRacingOnTheSameStateLetExactlyOneWin() throws Exception {
        BusinessKey key = key("race");
        ledger.recordStateChange(new StateChangeRequest(key, RequestId.random(), ReceivableState.NONE, ReceivableState.CREATED));
        ledger.recordStateChange(new StateChangeRequest(key, RequestId.random(), ReceivableState.CREATED, ReceivableState.CONFIRMED));

        // Two lenders try to finance, one buyer tries to settle, all from CONFIRMED at the same time.
        List<ReceivableState> targets = List.of(
                ReceivableState.FINANCING_REQUESTED, ReceivableState.SETTLED, ReceivableState.CANCELLED);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (ReceivableState target : targets) {
            tasks.add(() -> {
                start.await();
                try {
                    return ledger.recordStateChange(new StateChangeRequest(key, RequestId.random(), ReceivableState.CONFIRMED, target))
                            .applied();
                } catch (StateMismatchException e) {
                    return false;
                }
            });
        }
        int winners = 0;
        try (ExecutorService pool = Executors.newFixedThreadPool(targets.size())) {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (Callable<Boolean> task : tasks) {
                futures.add(pool.submit(task));
            }
            start.countDown();
            for (Future<Boolean> f : futures) {
                winners += f.get() ? 1 : 0;
            }
        }

        assertThat(winners).isEqualTo(1);
        assertThat(ledger.queryHistory(key)).hasSize(3);
    }
}
