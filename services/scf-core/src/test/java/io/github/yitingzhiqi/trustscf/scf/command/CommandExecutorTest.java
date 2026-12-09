package io.github.yitingzhiqi.trustscf.scf.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.scf.MutableClock;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class CommandExecutorTest {

    private static final String FP = CommandLog.fingerprint("RECEIVABLE_CONFIRM", 9L);

    private final CommandLog log = mock(CommandLog.class);
    private final PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
    private final CommandExecutor executor = new CommandExecutor(log, new TransactionTemplate(txManager),
            new MutableClock());
    private final AtomicInteger runs = new AtomicInteger();

    @Test
    void firstRequestRunsTheWorkAndClaimsTheId() {
        when(log.find("req-1")).thenReturn(Optional.empty());

        var result = executor.execute("req-1", "RECEIVABLE_CONFIRM", 9, FP, runs::incrementAndGet);

        assertThat(result).isEqualTo(new CommandExecutor.Result(9, false));
        assertThat(runs).hasValue(1);
        verify(log).insert(any(), any());
        verify(txManager).commit(any());
    }

    @Test
    void retryWithTheSameIdIsAReplayAndDoesNotRunAgain() {
        when(log.find("req-1")).thenReturn(Optional.of(new CommandLog.Entry("req-1", "RECEIVABLE_CONFIRM", FP, 9)));

        var result = executor.execute("req-1", "RECEIVABLE_CONFIRM", 9, FP, runs::incrementAndGet);

        assertThat(result).isEqualTo(new CommandExecutor.Result(9, true));
        assertThat(runs).hasValue(0);
        verify(log, never()).insert(any(), any());
    }

    @Test
    void sameIdForAnotherCommandIsAConflict() {
        when(log.find("req-1")).thenReturn(Optional.of(new CommandLog.Entry("req-1", "RECEIVABLE_CANCEL",
                CommandLog.fingerprint("RECEIVABLE_CANCEL", 9L), 9)));

        assertThatThrownBy(() -> executor.execute("req-1", "RECEIVABLE_CONFIRM", 9, FP, runs::incrementAndGet))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.REQUEST_ID_CONFLICT);
        assertThat(runs).hasValue(0);
    }

    @Test
    void sameIdForAnotherTargetIsAConflict() {
        when(log.find("req-1")).thenReturn(Optional.of(new CommandLog.Entry("req-1", "RECEIVABLE_CONFIRM",
                CommandLog.fingerprint("RECEIVABLE_CONFIRM", 8L), 8)));

        assertThatThrownBy(() -> executor.execute("req-1", "RECEIVABLE_CONFIRM", 9, FP, runs::incrementAndGet))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.REQUEST_ID_CONFLICT);
    }

    @Test
    void concurrentDuplicateThatLostTheRaceIsAnsweredAsAReplay() {
        // First lookup: nothing yet. The insert then hits the winner's primary key; the winner is visible afterwards.
        when(log.find("req-1")).thenReturn(Optional.empty())
                .thenReturn(Optional.of(new CommandLog.Entry("req-1", "RECEIVABLE_CONFIRM", FP, 9)));
        doThrow(new DuplicateKeyException("PRIMARY")).when(log).insert(any(), any());

        var result = executor.execute("req-1", "RECEIVABLE_CONFIRM", 9, FP, runs::incrementAndGet);

        assertThat(result).isEqualTo(new CommandExecutor.Result(9, true));
        assertThat(runs).hasValue(0);
        verify(txManager).rollback(any());
    }

    @Test
    void anotherUniqueKeyClashIsAConcurrentUpdate() {
        when(log.find("req-1")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> executor.execute("req-1", "RECEIVABLE_CONFIRM", 9, FP, () -> {
            throw new DuplicateKeyException("uk_goods_receipt_order");
        })).extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ScfErrorCode.CONCURRENT_UPDATE);
        verify(txManager).rollback(any());
    }

    @Test
    void failedWorkRollsBackAndLeavesTheIdFree() {
        when(log.find("req-1")).thenReturn(Optional.empty());
        var illegal = new BusinessException(ScfErrorCode.ILLEGAL_TRANSITION);

        assertThatThrownBy(() -> executor.execute("req-1", "RECEIVABLE_CONFIRM", 9, FP, () -> {
            throw illegal;
        })).isSameAs(illegal);
        verify(txManager).rollback(any());
        verify(txManager, never()).commit(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "has space", "é"})
    void invalidRequestIdsAreRefused(String requestId) {
        assertThatThrownBy(() -> executor.execute(requestId, "RECEIVABLE_CONFIRM", 9, FP, runs::incrementAndGet))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(CommonErrorCode.IDEMPOTENCY_KEY_MISSING);
    }

    @Test
    void tooLongOrMissingRequestIdIsRefused() {
        assertThatThrownBy(() -> executor.execute("x".repeat(129), "C", 1, FP, runs::incrementAndGet))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> executor.execute(null, "C", 1, FP, runs::incrementAndGet))
                .isInstanceOf(BusinessException.class);
        assertThat(runs).hasValue(0);
    }

    @Test
    void fingerprintSeparatesFields() {
        assertThat(CommandLog.fingerprint("C", "ab", "c")).isNotEqualTo(CommandLog.fingerprint("C", "a", "bc"));
        assertThat(CommandLog.fingerprint("C", 1L)).isEqualTo(CommandLog.fingerprint("C", 1L)).hasSize(64);
    }
}
