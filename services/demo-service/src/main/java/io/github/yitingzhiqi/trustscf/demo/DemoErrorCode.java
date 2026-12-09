package io.github.yitingzhiqi.trustscf.demo;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;

/** Service-specific error codes live in the service, prefixed with its domain. */
enum DemoErrorCode implements ErrorCode {

    ORDER_NOT_FOUND(404, "Demo order not found");

    private final int httpStatus;
    private final String defaultMessage;

    DemoErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    @Override
    public String code() {
        return "DEMO." + name();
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
