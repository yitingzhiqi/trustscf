package io.github.yitingzhiqi.trustscf.spike.ledger.fisco;

import java.util.List;

/**
 * The few chain operations {@link FiscoLedgerService} needs. It exists so that the mapping logic
 * (revert reasons to exceptions, ABI values to domain types) is unit-testable without a chain;
 * {@link FiscoContractGateway} is the only real implementation.
 */
public interface ContractGateway {

    /**
     * Send a transaction and wait for its receipt.
     *
     * @throws io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerUnavailableException when the
     *     node cannot be reached or times out
     */
    WriteOutcome send(String method, List<Object> params);

    /** Read-only call; returns the decoded output values, each unwrapped to a plain Java value. */
    List<Object> call(String method, List<Object> params);

    /**
     * Receipt of a transaction. {@code status == 0} means success; otherwise {@code message}
     * carries the revert reason (for example {@code "TL: hash conflict"}).
     * {@code outputs} are the unwrapped return values of the function.
     */
    record WriteOutcome(int status, String message, String txHash, long blockNumber, List<Object> outputs) {
        public WriteOutcome {
            message = message == null ? "" : message;
            outputs = outputs == null ? List.of() : List.copyOf(outputs);
        }

        public boolean succeeded() {
            return status == 0;
        }
    }
}
