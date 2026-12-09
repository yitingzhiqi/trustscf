package io.github.yitingzhiqi.trustscf.common.core.error;

import java.util.Objects;

/**
 * An expected failure that the caller can act on, carrying an {@link ErrorCode}.
 *
 * <p>The message is returned to API clients, so it must not contain secrets, personal data or
 * internal details. Unexpected failures should stay ordinary exceptions; the web layer maps them
 * to {@link CommonErrorCode#INTERNAL_ERROR} without exposing their message.
 */
public class BusinessException extends RuntimeException {

    private final transient ErrorCode errorCode;

    public BusinessException(ErrorCode errorCode) {
        this(errorCode, errorCode.defaultMessage(), null);
    }

    public BusinessException(ErrorCode errorCode, String message) {
        this(errorCode, message, null);
    }

    public BusinessException(ErrorCode errorCode, String message, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
    }

    public ErrorCode errorCode() {
        return errorCode;
    }
}
