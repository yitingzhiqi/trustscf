package io.github.yitingzhiqi.trustscf.scf;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;

/** Error codes of scf-core. Clients branch on {@link #code()}; never change the meaning of a released code. */
public enum ScfErrorCode implements ErrorCode {

    ORDER_NOT_FOUND(404, "Order not found"),
    RECEIVABLE_NOT_FOUND(404, "Receivable not found"),
    /** The requested state change is not allowed from the current state. */
    ILLEGAL_TRANSITION(409, "This state change is not allowed in the current state"),
    /** Another request changed the same record first (optimistic lock); read it again and retry. */
    CONCURRENT_UPDATE(409, "The record was changed by another request; reload and retry"),
    /** The request id was already used for a different command or payload. */
    REQUEST_ID_CONFLICT(409, "This request id was already used for a different request"),
    INVALID_QUANTITY(400, "Received quantity must be between 1 and the ordered quantity"),
    /** quantity x unit price does not fit the stored amount columns (DECIMAL(18,2)). */
    AMOUNT_OUT_OF_RANGE(400, "Order total (quantity x unit price) exceeds 9999999999999999.99");

    private final int httpStatus;
    private final String defaultMessage;

    ScfErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    @Override
    public String code() {
        return "SCF." + name();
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
