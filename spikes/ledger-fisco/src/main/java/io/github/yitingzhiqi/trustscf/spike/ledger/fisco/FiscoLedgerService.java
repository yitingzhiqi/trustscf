package io.github.yitingzhiqi.trustscf.spike.ledger.fisco;

import io.github.yitingzhiqi.trustscf.spike.ledger.api.AnchorReceipt;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.HashConflictException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.IllegalStateTransitionException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerEvent;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerService;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.RequestIdConflictException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.StateChangeRequest;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.StateMismatchException;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.TxReceipt;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.VerifyResult;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link LedgerService} on FISCO BCOS through the {@code TrustLedger} contract.
 *
 * <p>The contract is the authority on every rule; this class only translates. It still checks the
 * transition table before sending so that an obviously illegal request does not cost a transaction.
 */
public final class FiscoLedgerService implements LedgerService {

    static final String REVERT_HASH_CONFLICT = "TL: hash conflict";
    static final String REVERT_STATE_MISMATCH = "TL: state mismatch";
    static final String REVERT_ILLEGAL_TRANSITION = "TL: illegal transition";
    static final String REVERT_REQUEST_ID_REUSED = "TL: request id reused";

    private static final int KIND_ANCHOR = 1;
    private static final int KIND_STATE = 2;

    private final ContractGateway gateway;

    public FiscoLedgerService(ContractGateway gateway) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
    }

    @Override
    public AnchorReceipt anchorHash(AnchorRequest request) {
        BusinessKey key = request.businessKey();
        ContractGateway.WriteOutcome outcome =
                gateway.send("anchorHash", List.of(key.value(), request.hash().toBytes()));
        if (!outcome.succeeded()) {
            throw translateRevert(outcome, key, null);
        }
        return new AnchorReceipt(key, request.hash(), receipt(outcome));
    }

    @Override
    public VerifyResult verifyHash(BusinessKey businessKey, Digest hash) {
        Objects.requireNonNull(businessKey, "businessKey");
        Objects.requireNonNull(hash, "hash");
        List<Object> out = gateway.call("getAnchor", List.of(businessKey.value()));
        byte[] onChain = AbiValues.toBytes(single(out, "getAnchor"));
        Optional<Digest> anchored = isAllZero(onChain) ? Optional.empty() : Optional.of(Digest.of(onChain));
        return VerifyResult.compare(hash, anchored);
    }

    @Override
    public TxReceipt recordStateChange(StateChangeRequest request) {
        BusinessKey key = request.businessKey();
        if (!request.from().canTransitionTo(request.to())) {
            // Safe to check up front: a replay of an applied change is always a legal transition.
            throw new IllegalStateTransitionException(request.from(), request.to());
        }
        ContractGateway.WriteOutcome outcome = gateway.send("recordStateChange", List.of(
                key.value(),
                request.requestId().value(),
                BigInteger.valueOf(request.from().code()),
                BigInteger.valueOf(request.to().code())));
        if (!outcome.succeeded()) {
            throw translateRevert(outcome, key, request);
        }
        return receipt(outcome);
    }

    @Override
    public List<LedgerEvent> queryHistory(BusinessKey businessKey) {
        Objects.requireNonNull(businessKey, "businessKey");
        List<Object> out = gateway.call("getHistory", List.of(businessKey.value()));
        if (out.size() != 6) {
            throw new LedgerException("getHistory returned " + out.size() + " values, expected 6");
        }
        List<?> kinds = AbiValues.toList(out.get(0));
        List<?> hashes = AbiValues.toList(out.get(1));
        List<?> froms = AbiValues.toList(out.get(2));
        List<?> tos = AbiValues.toList(out.get(3));
        List<?> blocks = AbiValues.toList(out.get(4));
        List<?> times = AbiValues.toList(out.get(5));
        List<LedgerEvent> events = new ArrayList<>(kinds.size());
        for (int i = 0; i < kinds.size(); i++) {
            int kind = AbiValues.toBigInteger(kinds.get(i)).intValueExact();
            long block = AbiValues.toBigInteger(blocks.get(i)).longValueExact();
            Instant at = toInstant(AbiValues.toBigInteger(times.get(i)));
            events.add(switch (kind) {
                case KIND_ANCHOR -> LedgerEvent.anchor(businessKey, Digest.of(AbiValues.toBytes(hashes.get(i))), block, at);
                case KIND_STATE -> LedgerEvent.stateChange(
                        businessKey,
                        ReceivableState.fromCode(AbiValues.toBigInteger(froms.get(i)).intValueExact()),
                        ReceivableState.fromCode(AbiValues.toBigInteger(tos.get(i)).intValueExact()),
                        block,
                        at);
                default -> throw new LedgerException("Unknown history record kind " + kind);
            });
        }
        return List.copyOf(events);
    }

    private static TxReceipt receipt(ContractGateway.WriteOutcome outcome) {
        boolean applied = outcome.outputs().isEmpty() || AbiValues.toBoolean(outcome.outputs().getFirst());
        return new TxReceipt(outcome.txHash(), outcome.blockNumber(), applied);
    }

    private static LedgerException translateRevert(
            ContractGateway.WriteOutcome outcome, BusinessKey key, StateChangeRequest stateChange) {
        String message = outcome.message();
        if (message.contains(REVERT_HASH_CONFLICT)) {
            return new HashConflictException(key);
        }
        if (stateChange != null && message.contains(REVERT_STATE_MISMATCH)) {
            return new StateMismatchException(key, stateChange.from());
        }
        if (stateChange != null && message.contains(REVERT_REQUEST_ID_REUSED)) {
            return new RequestIdConflictException(key, stateChange.requestId());
        }
        if (stateChange != null && message.contains(REVERT_ILLEGAL_TRANSITION)) {
            return new IllegalStateTransitionException(stateChange.from(), stateChange.to());
        }
        return new LedgerException("Transaction " + outcome.txHash() + " failed with status "
                + outcome.status() + ": " + message);
    }

    /**
     * FISCO BCOS 3.x reports block.timestamp in milliseconds (Ethereum uses seconds). Values that
     * look like seconds are accepted too, so the adapter also works on an EVM chain such as Besu.
     */
    static Instant toInstant(BigInteger timestamp) {
        long value = timestamp.longValueExact();
        return value >= 100_000_000_000L ? Instant.ofEpochMilli(value) : Instant.ofEpochSecond(value);
    }

    private static Object single(List<Object> out, String method) {
        if (out.size() != 1) {
            throw new LedgerException(method + " returned " + out.size() + " values, expected 1");
        }
        return out.getFirst();
    }

    private static boolean isAllZero(byte[] value) {
        for (byte b : value) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }
}
