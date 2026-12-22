package io.github.yitingzhiqi.trustscf.ledger;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;
import java.util.Arrays;
import java.util.Optional;

/** Error codes of the ledger service, returned in the {@code code} field of the error body. */
public enum LedgerErrorCode implements ErrorCode {

    HASH_CONFLICT(409, "A different hash is already anchored under this business key; use a new key for a new version"),
    STATE_MISMATCH(409, "The on-chain state is not the expected 'from' state"),
    ILLEGAL_TRANSITION(422, "The transition is not part of the receivable state machine"),
    REQUEST_ID_CONFLICT(409, "This request id was already used for a different transition"),
    CHAIN_UNAVAILABLE(503, "The chain is temporarily unavailable; retry later"),
    MESSAGE_NOT_FOUND(404, "Ledger message not found"),
    MESSAGE_NOT_REPLAYABLE(409, "This message cannot be replayed"),
    MESSAGE_NOT_DISCARDABLE(409, "Only failed or dead-lettered messages can be discarded"),
    /** An operator gave the message up for good; repeating the request does not bring it back. */
    MESSAGE_DISCARDED(409, "An operator discarded this message; it will not be sent to the chain");

    private final int httpStatus;
    private final String defaultMessage;

    LedgerErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    /** The constant whose {@link #code()} is {@code code}, if any. */
    public static Optional<LedgerErrorCode> fromCode(String code) {
        return Arrays.stream(values()).filter(c -> c.code().equals(code)).findFirst();
    }

    @Override
    public String code() {
        return "LEDGER." + name();
    }

    @Override
    public int httpStatus() {
        return httpStatus;
    }

    @Override
    public String defaultMessage() {
        return defaultMessage;
    }
}
