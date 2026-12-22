package io.github.yitingzhiqi.trustscf.scf;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;

/** Error codes of scf-core. Clients branch on {@link #code()}; never change the meaning of a released code. */
public enum ScfErrorCode implements ErrorCode {

    ORDER_NOT_FOUND(404, "Order not found"),
    RECEIVABLE_NOT_FOUND(404, "Receivable not found"),
    FINANCING_NOT_FOUND(404, "Financing not found"),
    DISBURSEMENT_CONFIRMATION_NOT_FOUND(404, "Disbursement confirmation not found"),
    /** The requested state change is not allowed from the current state. */
    ILLEGAL_TRANSITION(409, "This state change is not allowed in the current state"),
    /** Another request changed the same record first (optimistic lock); read it again and retry. */
    CONCURRENT_UPDATE(409, "The record was changed by another request; reload and retry"),
    /** The request id was already used for a different command or payload. */
    REQUEST_ID_CONFLICT(409, "This request id was already used for a different request"),
    INVALID_QUANTITY(400, "Received quantity must be between 1 and the ordered quantity"),
    /** quantity x unit price does not fit the stored amount columns (DECIMAL(18,2)). */
    AMOUNT_OUT_OF_RANGE(400, "Order total (quantity x unit price) exceeds 9999999999999999.99"),
    INVALID_FINANCING_AMOUNT(400, "Financing amount must be positive and fit DECIMAL(18,2)"),
    INSUFFICIENT_FINANCING_CREDIT(409, "Receivable has insufficient remaining financing credit"),
    DUPLICATE_FINANCING_APPLICATION(409, "This application reference was already used for this receivable"),
    DISBURSEMENT_CONFIRMATION_REQUIRED(409, "A pending disbursement with the matching confirmation id is required"),
    DISBURSEMENT_CONFIRMATION_PENDING(409, "A disbursement is already pending confirmation"),
    DISBURSEMENT_CONFIRMATION_EXPIRED(409, "Disbursement confirmation has expired; prepare a new one"),
    OUTBOX_MESSAGE_NOT_FOUND(404, "Outbox message not found"),
    OUTBOX_MESSAGE_NOT_REPLAYABLE(409, "This outbox message cannot be replayed"),
    OUTBOX_MESSAGE_NOT_DISCARDABLE(409, "Only failed outbox messages can be discarded");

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
