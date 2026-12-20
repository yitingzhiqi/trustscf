package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;

enum VerifyErrorCode implements ErrorCode {

    INVALID_BATCH_ID(400, "Batch id must match [A-Za-z0-9_-]{1,64}"),
    INVALID_WINDOW(400, "Window must look like 20261209T0800Z"),
    WINDOW_NOT_FOUND(404, "No such window for this batch"),
    VERIFY_UNAVAILABLE(503, "Object storage, the ledger or the time-series store is unavailable");

    private final int httpStatus;
    private final String defaultMessage;

    VerifyErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    @Override
    public String code() {
        return "IOT." + name();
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
