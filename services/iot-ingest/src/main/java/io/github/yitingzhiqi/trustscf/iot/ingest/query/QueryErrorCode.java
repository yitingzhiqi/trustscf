package io.github.yitingzhiqi.trustscf.iot.ingest.query;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;

enum QueryErrorCode implements ErrorCode {

    INVALID_BATCH_ID(400, "Batch id must match [A-Za-z0-9_-]{1,64}"),
    INVALID_LIMIT(400, "limit must be 1 to " + BatchWindowController.MAX_LIMIT),
    QUERY_UNAVAILABLE(503, "The IoT time-series store is unavailable");

    private final int httpStatus;
    private final String defaultMessage;

    QueryErrorCode(int httpStatus, String defaultMessage) {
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
