package io.github.yitingzhiqi.trustscf.spike.ledger.inmemory;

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
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Reference implementation with exactly the semantics of {@code TrustLedger.sol}, one "block" per
 * write. Used by unit tests of business services so that they do not need a chain. The shared
 * {@code LedgerServiceContract} test suite runs against this class and against the FISCO adapter.
 * Thread-safe: every method is synchronized, like a chain that orders all writes.
 */
public final class InMemoryLedgerService implements LedgerService {

    private final Clock clock;
    private final Map<BusinessKey, Digest> anchors = new HashMap<>();
    private final Map<BusinessKey, ReceivableState> states = new HashMap<>();
    /** Applied request ids per key, with the transition they applied (TrustLedger.requests). */
    private final Map<BusinessKey, Map<RequestId, Transition>> requests = new HashMap<>();
    private final Map<BusinessKey, List<LedgerEvent>> histories = new HashMap<>();
    private long blockNumber;

    public InMemoryLedgerService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public InMemoryLedgerService() {
        this(Clock.systemUTC());
    }

    @Override
    public synchronized AnchorReceipt anchorHash(AnchorRequest request) {
        BusinessKey key = request.businessKey();
        Digest existing = anchors.get(key);
        if (request.hash().equals(existing)) {
            return new AnchorReceipt(key, existing, nextReceipt(false));
        }
        if (existing != null) {
            throw new HashConflictException(key);
        }
        TxReceipt receipt = nextReceipt(true);
        anchors.put(key, request.hash());
        history(key).add(LedgerEvent.anchor(key, request.hash(), receipt.blockNumber(), clock.instant()));
        return new AnchorReceipt(key, request.hash(), receipt);
    }

    @Override
    public synchronized VerifyResult verifyHash(BusinessKey businessKey, Digest hash) {
        Objects.requireNonNull(businessKey, "businessKey");
        Objects.requireNonNull(hash, "hash");
        return VerifyResult.compare(hash, Optional.ofNullable(anchors.get(businessKey)));
    }

    @Override
    public synchronized TxReceipt recordStateChange(StateChangeRequest request) {
        BusinessKey key = request.businessKey();
        Transition transition = new Transition(request.from(), request.to());
        Map<RequestId, Transition> seen = requests.computeIfAbsent(key, k -> new HashMap<>());
        Transition applied = seen.get(request.requestId());
        if (applied != null) {
            if (!applied.equals(transition)) {
                throw new RequestIdConflictException(key, request.requestId());
            }
            return nextReceipt(false);
        }
        ReceivableState current = states.getOrDefault(key, ReceivableState.NONE);
        if (current != request.from()) {
            throw new StateMismatchException(key, request.from(), current);
        }
        if (!request.from().canTransitionTo(request.to())) {
            throw new IllegalStateTransitionException(request.from(), request.to());
        }
        TxReceipt receipt = nextReceipt(true);
        states.put(key, request.to());
        seen.put(request.requestId(), transition);
        history(key).add(LedgerEvent.stateChange(key, request.from(), request.to(), receipt.blockNumber(), clock.instant()));
        return receipt;
    }

    @Override
    public synchronized List<LedgerEvent> queryHistory(BusinessKey businessKey) {
        Objects.requireNonNull(businessKey, "businessKey");
        return List.copyOf(histories.getOrDefault(businessKey, List.of()));
    }

    private List<LedgerEvent> history(BusinessKey key) {
        return histories.computeIfAbsent(key, k -> new ArrayList<>());
    }

    private record Transition(ReceivableState from, ReceivableState to) {
    }

    private TxReceipt nextReceipt(boolean applied) {
        blockNumber++;
        return new TxReceipt("mem-" + blockNumber, blockNumber, applied);
    }
}
