package io.github.yitingzhiqi.trustscf.spike.ledger.fisco;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.spike.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.HashConflictException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.IllegalStateTransitionException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerEvent;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.RequestId;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.RequestIdConflictException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.StateChangeRequest;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.StateMismatchException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.VerifyResult;
import io.github.yitingzhiqi.trustscf.spike.ledger.fisco.ContractGateway.WriteOutcome;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Translation logic of the FISCO adapter, without a chain. The chain behaviour itself is covered by
 * {@code FiscoLedgerServiceIT}, which runs the shared contract suite against a real node.
 */
class FiscoLedgerServiceTest {

    private static final BusinessKey KEY = BusinessKey.of("RCV-1");
    private static final Digest HASH = Digest.sha256(new byte[] {42});
    private static final RequestId REQ = RequestId.of("MSG-42");

    private final ContractGateway gateway = mock(ContractGateway.class);
    private final FiscoLedgerService ledger = new FiscoLedgerService(gateway);

    private static WriteOutcome ok(boolean applied) {
        return new WriteOutcome(0, "", "0xabc", 7, List.of(applied));
    }

    private static WriteOutcome revert(String reason) {
        return new WriteOutcome(16, reason, "0xdef", 8, List.of());
    }

    @Test
    void anchorPassesKeyAndRawBytesAndReportsReplay() {
        when(gateway.send(eq("anchorHash"), anyList())).thenReturn(ok(false));

        var receipt = ledger.anchorHash(new AnchorRequest(KEY, HASH));

        assertThat(receipt.created()).isFalse();
        assertThat(receipt.tx().txHash()).isEqualTo("0xabc");
        assertThat(receipt.tx().blockNumber()).isEqualTo(7);
    }

    @Test
    void revertReasonsBecomeTypedExceptions() {
        when(gateway.send(eq("anchorHash"), anyList())).thenReturn(revert("TL: hash conflict"));
        assertThatThrownBy(() -> ledger.anchorHash(new AnchorRequest(KEY, HASH)))
                .isInstanceOf(HashConflictException.class);

        when(gateway.send(eq("recordStateChange"), anyList())).thenReturn(revert("TL: state mismatch"));
        assertThatThrownBy(() -> ledger.recordStateChange(
                        new StateChangeRequest(KEY, REQ, ReceivableState.CREATED, ReceivableState.CONFIRMED)))
                .isInstanceOf(StateMismatchException.class);

        when(gateway.send(eq("recordStateChange"), anyList())).thenReturn(revert("TL: illegal transition"));
        assertThatThrownBy(() -> ledger.recordStateChange(
                        new StateChangeRequest(KEY, REQ, ReceivableState.CREATED, ReceivableState.CONFIRMED)))
                .isInstanceOf(IllegalStateTransitionException.class);
    }

    @Test
    void unknownRevertIsANonRetryableLedgerException() {
        when(gateway.send(eq("anchorHash"), anyList())).thenReturn(revert("TL: caller is not the owner"));

        assertThatThrownBy(() -> ledger.anchorHash(new AnchorRequest(KEY, HASH)))
                .isExactlyInstanceOf(LedgerException.class)
                .hasMessageContaining("not the owner")
                .satisfies(e -> assertThat(((LedgerException) e).isRetryable()).isFalse());
    }

    @Test
    void unavailabilityPropagatesAsRetryable() {
        when(gateway.send(anyString(), anyList())).thenThrow(new LedgerUnavailableException("timeout", null));

        assertThatThrownBy(() -> ledger.anchorHash(new AnchorRequest(KEY, HASH)))
                .isInstanceOf(LedgerUnavailableException.class)
                .satisfies(e -> assertThat(((LedgerException) e).isRetryable()).isTrue());
    }

    @Test
    void obviouslyIllegalTransitionsNeverCostATransaction() {
        assertThatThrownBy(() -> ledger.recordStateChange(
                        new StateChangeRequest(KEY, REQ, ReceivableState.CREATED, ReceivableState.FINANCED)))
                .isInstanceOf(IllegalStateTransitionException.class);
        verify(gateway, never()).send(anyString(), anyList());
    }

    @Test
    void requestIdReuseRevertBecomesANonRetryableConflict() {
        when(gateway.send(eq("recordStateChange"), anyList())).thenReturn(revert("TL: request id reused"));

        assertThatThrownBy(() -> ledger.recordStateChange(
                        new StateChangeRequest(KEY, REQ, ReceivableState.CREATED, ReceivableState.CONFIRMED)))
                .isInstanceOf(RequestIdConflictException.class)
                .satisfies(e -> assertThat(((RequestIdConflictException) e).isRetryable()).isFalse());
    }

    @Test
    void stateCodesAndRequestIdAreSentInContractOrder() {
        when(gateway.send(eq("recordStateChange"), anyList())).thenReturn(ok(true));

        ledger.recordStateChange(new StateChangeRequest(KEY, REQ, ReceivableState.CONFIRMED, ReceivableState.FINANCING_REQUESTED));

        verify(gateway).send("recordStateChange", List.of("RCV-1", "MSG-42", BigInteger.TWO, BigInteger.valueOf(3)));
    }

    @Test
    void zeroBytes32MeansNotAnchored() {
        when(gateway.call(eq("getAnchor"), anyList())).thenReturn(List.of(new byte[32]));

        assertThat(ledger.verifyHash(KEY, HASH).status()).isEqualTo(VerifyResult.Status.NOT_ANCHORED);

        when(gateway.call(eq("getAnchor"), anyList())).thenReturn(List.of(HASH.toBytes()));
        assertThat(ledger.verifyHash(KEY, HASH).matches()).isTrue();
    }

    @Test
    void decodesHistoryFromParallelArrays() {
        long millis = 1_765_000_000_000L;
        when(gateway.call(eq("getHistory"), anyList())).thenReturn(List.of(
                List.of(BigInteger.TWO, BigInteger.ONE),
                List.of(new byte[32], HASH.toBytes()),
                List.of(BigInteger.ZERO, BigInteger.ZERO),
                List.of(BigInteger.ONE, BigInteger.ZERO),
                List.of(BigInteger.valueOf(10), BigInteger.valueOf(11)),
                List.of(BigInteger.valueOf(millis), BigInteger.valueOf(millis + 1000))));

        List<LedgerEvent> history = ledger.queryHistory(KEY);

        assertThat(history).hasSize(2);
        assertThat(history.get(0).kind()).isEqualTo(LedgerEvent.Kind.STATE_CHANGE);
        assertThat(history.get(0).to()).isEqualTo(ReceivableState.CREATED);
        assertThat(history.get(0).timestamp()).isEqualTo(Instant.ofEpochMilli(millis));
        assertThat(history.get(1).hash()).isEqualTo(HASH);
        assertThat(history.get(1).blockNumber()).isEqualTo(11);
    }

    @Test
    void timestampsInSecondsAreAlsoUnderstood() {
        assertThat(FiscoLedgerService.toInstant(BigInteger.valueOf(1_765_000_000L)))
                .isEqualTo(Instant.ofEpochSecond(1_765_000_000L));
    }

    @Test
    void malformedCallOutputIsReported() {
        when(gateway.call(eq("getHistory"), anyList())).thenReturn(List.of());
        assertThatThrownBy(() -> ledger.queryHistory(KEY)).isInstanceOf(LedgerException.class);
    }
}
