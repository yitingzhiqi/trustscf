package io.github.yitingzhiqi.trustscf.common.core.error;

/** Error codes that every service may return. Service-specific codes live in each service. */
public enum CommonErrorCode implements ErrorCode {

    VALIDATION_FAILED(400, "Request validation failed"),
    BAD_REQUEST(400, "Malformed request"),
    IDEMPOTENCY_KEY_MISSING(400, "Header Idempotency-Key is required and must be 1-128 visible ASCII characters"),
    UNAUTHORIZED(401, "Authentication required"),
    FORBIDDEN(403, "Access denied"),
    NOT_FOUND(404, "Resource not found"),
    METHOD_NOT_ALLOWED(405, "Method not allowed"),
    CONFLICT(409, "Request conflicts with the current state"),
    DUPLICATE_REQUEST(409, "This idempotency key has already been processed"),
    REQUEST_IN_PROGRESS(409, "A request with this idempotency key is still being processed; retry later"),
    TOO_MANY_REQUESTS(429, "Too many requests"),
    INTERNAL_ERROR(500, "Internal error"),
    DEPENDENCY_UNAVAILABLE(503, "A dependency is temporarily unavailable; retry later");

    private final int httpStatus;
    private final String defaultMessage;

    CommonErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    @Override
    public String code() {
        return "COMMON." + name();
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
