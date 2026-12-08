package io.github.yitingzhiqi.trustscf.spike.ledger.api;

/**
 * The request id was already applied to this key with a different transition. A caller bug
 * (an id reused for another decision), not a transient failure: never retried.
 */
public class RequestIdConflictException extends LedgerException {
    private static final long serialVersionUID = 1L;

    public RequestIdConflictException(BusinessKey key, RequestId requestId) {
        super("Request id " + requestId + " was already used for a different transition of " + key);
    }
}
