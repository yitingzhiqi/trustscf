package io.github.yitingzhiqi.trustscf.iot.ingest;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;

enum IotErrorCode implements ErrorCode {

    INVALID_DEVICE_ID(400, "Device id must match [A-Za-z0-9_-]{1,64}"),
    INVALID_PUBLIC_KEY(400, "Public key must be a Base64 X.509 Ed25519 key"),
    DEVICE_KEY_CONFLICT(409, "Device already registered with a different public key");

    private final int httpStatus;
    private final String defaultMessage;

    IotErrorCode(int httpStatus, String defaultMessage) {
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
