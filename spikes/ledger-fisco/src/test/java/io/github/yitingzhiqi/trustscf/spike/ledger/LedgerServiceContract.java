package io.github.yitingzhiqi.trustscf.spike.ledger;

import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.CANCELLED;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.CONFIRMED;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.CREATED;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.FINANCED;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.FINANCING_REQUESTED;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.NONE;
import static io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState.SETTLED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.spike.ledger.api.AnchorReceipt;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.HashConflictException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.IllegalStateTransitionException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerEvent;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerService;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.RequestId;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.RequestIdConflictException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.StateChangeRequest;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.StateMismatchException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.TxReceipt;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.VerifyResult;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Behaviour every {@link LedgerService} implementation must have. Runs against the in-memory
 * reference implementation in unit tests and against a real FISCO BCOS chain in the IT, which
 * proves both behave the same. Keys are unique per test because a real chain keeps its state.
 */
public abstract class LedgerServiceContract {

    protected LedgerService ledger;
    private String prefix;

    protected abstract LedgerService createLedger();

    @BeforeEach
    void setUpLedger() {
        ledger = createLedger();
        prefix = "T-" + UUID.randomUUID().toString().substring(0, 8) + "-";
    }

    protected BusinessKey key(String name) {
        return BusinessKey.of(prefix + name);
    }

    private static Digest sha(String content) {
        return Digest.sha256(content.getBytes(StandardCharsets.UTF_8));
    }

    /** A new business decision: a fresh request id. */
    private TxReceipt move(BusinessKey key, ReceivableState from, ReceivableState to) {
        return move(key, RequestId.random(), from, to);
    }

    /** Same request id = a retry of the same decision. */
    private TxReceipt move(BusinessKey key, RequestId id, ReceivableState from, ReceivableState to) {
        return ledger.recordStateChange(new StateChangeRequest(key, id, from, to));
    }

    @Test
    void anchorsANewHashAndVerifiesIt() {
        BusinessKey key = key("doc-1");
        AnchorReceipt receipt = ledger.anchorHash(new AnchorRequest(key, sha("contract v1")));

        assertThat(receipt.created()).isTrue();
        assertThat(receipt.tx().txHash()).isNotBlank();
        assertThat(ledger.verifyHash(key, sha("contract v1")).status()).isEqualTo(VerifyResult.Status.MATCH);
    }

    @Test
    void anchoringTheSameHashTwiceIsAnIdempotentReplay() {
        BusinessKey key = key("doc-2");
        ledger.anchorHash(new AnchorRequest(key, sha("x")));

        AnchorReceipt replay = ledger.anchorHash(new AnchorRequest(key, sha("x")));

        assertThat(replay.created()).isFalse();
        assertThat(ledger.queryHistory(key)).hasSize(1);
    }

    @Test
    void anchoringADifferentHashForTheSameKeyIsAConflict() {
        BusinessKey key = key("doc-3");
        ledger.anchorHash(new AnchorRequest(key, sha("original")));

        assertThatThrownBy(() -> ledger.anchorHash(new AnchorRequest(key, sha("tampered"))))
                .isInstanceOf(HashConflictException.class)
                .satisfies(e -> assertThat(((HashConflictException) e).isRetryable()).isFalse());
        assertThat(ledger.verifyHash(key, sha("original")).matches()).isTrue();
    }

    @Test
    void verifyDetectsTamperingAndMissingAnchors() {
        BusinessKey key = key("doc-4");
        ledger.anchorHash(new AnchorRequest(key, sha("original")));

        VerifyResult tampered = ledger.verifyHash(key, sha("tampered"));
        assertThat(tampered.status()).isEqualTo(VerifyResult.Status.MISMATCH);
        assertThat(tampered.onChain()).contains(sha("original"));

        VerifyResult missing = ledger.verifyHash(key("never-anchored"), sha("original"));
        assertThat(missing.status()).isEqualTo(VerifyResult.Status.NOT_ANCHORED);
        assertThat(missing.onChain()).isEmpty();
    }

    @Test
    void walksTheFullFinancingLifecycleAndRecordsHistoryInOrder() {
        BusinessKey key = key("rcv-1");
        move(key, NONE, CREATED);
        move(key, CREATED, CONFIRMED);
        move(key, CONFIRMED, FINANCING_REQUESTED);
        move(key, FINANCING_REQUESTED, FINANCED);
        TxReceipt last = move(key, FINANCED, SETTLED);

        assertThat(last.applied()).isTrue();
        List<LedgerEvent> history = ledger.queryHistory(key);
        assertThat(history).extracting(LedgerEvent::to)
                .containsExactly(CREATED, CONFIRMED, FINANCING_REQUESTED, FINANCED, SETTLED);
        assertThat(history).extracting(LedgerEvent::kind).containsOnly(LedgerEvent.Kind.STATE_CHANGE);
        assertThat(history).extracting(LedgerEvent::blockNumber).isSorted();
    }

    @Test
    void retryingAnAppliedRequestIsANoOp() {
        BusinessKey key = key("rcv-2");
        RequestId create = RequestId.random();
        move(key, create, NONE, CREATED);

        TxReceipt replay = move(key, create, NONE, CREATED);

        assertThat(replay.applied()).isFalse();
        assertThat(ledger.queryHistory(key)).hasSize(1);
    }

    @Test
    void aLateRetryAfterTheStateCameBackIsStillANoOp() {
        BusinessKey key = key("rcv-2b");
        move(key, NONE, CREATED);
        move(key, CREATED, CONFIRMED);
        RequestId firstFinancing = RequestId.random();
        move(key, firstFinancing, CONFIRMED, FINANCING_REQUESTED);
        move(key, FINANCING_REQUESTED, CONFIRMED);   // financing rejected: back to CONFIRMED

        // The first financing request is redelivered late. It must not open a second financing.
        TxReceipt lateRetry = move(key, firstFinancing, CONFIRMED, FINANCING_REQUESTED);

        assertThat(lateRetry.applied()).isFalse();
        assertThat(ledger.queryHistory(key)).hasSize(4);
        assertThat(ledger.queryHistory(key).getLast().to()).isEqualTo(CONFIRMED);
    }

    @Test
    void aGenuinelyNewRequestAfterTheStateCameBackIsApplied() {
        BusinessKey key = key("rcv-2c");
        move(key, NONE, CREATED);
        move(key, CREATED, CONFIRMED);
        move(key, CONFIRMED, FINANCING_REQUESTED);
        move(key, FINANCING_REQUESTED, CONFIRMED);

        TxReceipt secondFinancing = move(key, RequestId.random(), CONFIRMED, FINANCING_REQUESTED);

        assertThat(secondFinancing.applied()).isTrue();
        assertThat(ledger.queryHistory(key)).hasSize(5);
    }

    @Test
    void reusingARequestIdForAnotherTransitionIsRejected() {
        BusinessKey key = key("rcv-2d");
        RequestId id = RequestId.random();
        move(key, id, NONE, CREATED);

        assertThatThrownBy(() -> move(key, id, CREATED, CONFIRMED))
                .isInstanceOf(RequestIdConflictException.class)
                .satisfies(e -> assertThat(((RequestIdConflictException) e).isRetryable()).isFalse());
        assertThat(ledger.queryHistory(key)).hasSize(1);
    }

    @Test
    void theSameRequestIdOnAnotherKeyIsIndependent() {
        RequestId id = RequestId.random();
        assertThat(move(key("rcv-2e"), id, NONE, CREATED).applied()).isTrue();
        assertThat(move(key("rcv-2f"), id, NONE, CREATED).applied()).isTrue();
    }

    @Test
    void rejectsAChangeWhenTheExpectedStateIsStale() {
        BusinessKey key = key("rcv-3");
        move(key, NONE, CREATED);
        move(key, CREATED, CONFIRMED);

        // A second writer still believes the receivable is CREATED and tries to cancel it.
        assertThatThrownBy(() -> move(key, CREATED, CANCELLED)).isInstanceOf(StateMismatchException.class);
        assertThat(ledger.queryHistory(key)).hasSize(2);
    }

    @Test
    void rejectsIllegalTransitions() {
        BusinessKey key = key("rcv-4");
        move(key, NONE, CREATED);

        // Skipping confirmation would allow financing an unconfirmed receivable.
        assertThatThrownBy(() -> move(key, CREATED, FINANCED)).isInstanceOf(IllegalStateTransitionException.class);
        assertThatThrownBy(() -> move(key("rcv-4b"), NONE, CONFIRMED))
                .isInstanceOf(IllegalStateTransitionException.class);
    }

    @Test
    void terminalStatesAcceptNoFurtherChanges() {
        BusinessKey key = key("rcv-5");
        move(key, NONE, CREATED);
        move(key, CREATED, CANCELLED);

        assertThatThrownBy(() -> move(key, CANCELLED, CONFIRMED))
                .isInstanceOf(IllegalStateTransitionException.class);
    }

    @Test
    void aRejectedFinancingRequestReturnsToConfirmed() {
        BusinessKey key = key("rcv-6");
        move(key, NONE, CREATED);
        move(key, CREATED, CONFIRMED);
        move(key, CONFIRMED, FINANCING_REQUESTED);

        assertThat(move(key, FINANCING_REQUESTED, CONFIRMED).applied()).isTrue();
        assertThat(move(key, CONFIRMED, FINANCING_REQUESTED).applied()).isTrue();
    }

    @Test
    void anchorsAndStateChangesShareOneHistoryPerKey() {
        BusinessKey key = key("rcv-7");
        move(key, NONE, CREATED);
        ledger.anchorHash(new AnchorRequest(key, sha("invoice")));

        List<LedgerEvent> history = ledger.queryHistory(key);
        assertThat(history).extracting(LedgerEvent::kind)
                .containsExactly(LedgerEvent.Kind.STATE_CHANGE, LedgerEvent.Kind.ANCHOR);
        assertThat(history.get(1).hash()).isEqualTo(sha("invoice"));
        assertThat(ledger.queryHistory(key("other"))).isEmpty();
    }
}
