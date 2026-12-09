package io.github.yitingzhiqi.trustscf.flink.iot;

/**
 * The ledger service's HTTP API as this job uses it (services/ledger/README.md). The Flink job runs on
 * JDK 21 and cannot load the JDK 25 {@code ledger-api} classes, so it talks JSON; the LedgerService
 * interface itself is unchanged.
 */
public interface LedgerClient extends AutoCloseable {

    /**
     * {@code POST /api/ledger/anchors}. Idempotent on the ledger side by (business key, hash).
     *
     * @throws LedgerUnavailableException when the ledger service cannot be reached after retries
     */
    AnchorOutcome anchor(String businessKey, String hashHex);

    /** {@code GET /api/ledger/anchors/{key}/verification?hash=...}, read straight from the chain. */
    VerifyOutcome verify(String businessKey, String hashHex);

    @Override
    void close();

    /**
     * @param status    {@code SUCCEEDED} on chain; {@code PENDING} accepted, the ledger retries the chain;
     *                  {@code DEAD} the ledger gave up (operator replay); {@code CONFLICT} another hash is
     *                  anchored under this key; {@code REJECTED} the ledger refused the request (a bug here)
     * @param messageId ledger message-table id, null when rejected
     */
    record AnchorOutcome(Status status, Long messageId, String txHash, String errorCode) {
        public enum Status { SUCCEEDED, PENDING, DEAD, CONFLICT, REJECTED }
    }

    record VerifyOutcome(Status status, String onChainHash) {
        public enum Status { MATCH, MISMATCH, NOT_ANCHORED }
    }

    /** The ledger service did not answer usefully; transient, the caller may retry or fail the task. */
    final class LedgerUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public LedgerUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
