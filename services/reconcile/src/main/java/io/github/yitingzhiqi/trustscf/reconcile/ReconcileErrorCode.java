package io.github.yitingzhiqi.trustscf.reconcile;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;

/** Error codes of reconcile. Clients branch on {@link #code()}; never change the meaning of a released code. */
public enum ReconcileErrorCode implements ErrorCode {

    /** The batch has no documents yet, so there is nothing to reconcile or report. */
    BATCH_NOT_FOUND(404, "No documents in this batch"),
    RUN_NOT_FOUND(404, "Reconciliation run not found"),
    DISCREPANCY_NOT_FOUND(404, "Discrepancy not found"),
    DOCUMENT_NOT_FOUND(404, "Document not found"),
    /** Arbitration needs the ledger; it answered with an error or not at all. Retry later. */
    LEDGER_UNAVAILABLE(503, "The ledger could not be asked; retry later");

    private final int httpStatus;
    private final String defaultMessage;

    ReconcileErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    @Override
    public String code() {
        return "RECON." + name();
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
