package io.github.yitingzhiqi.trustscf.llmgateway;

final class GatewayError extends RuntimeException {

    private final int status;
    private final String type;
    private final String code;
    private final String retryAfter;

    GatewayError(int status, String type, String code, String message) {
        this(status, type, code, message, null);
    }

    GatewayError(int status, String type, String code, String message, String retryAfter) {
        super(message);
        this.status = status;
        this.type = type;
        this.code = code;
        this.retryAfter = retryAfter;
    }

    int status() { return status; }
    String type() { return type; }
    String code() { return code; }
    String retryAfter() { return retryAfter; }

    static GatewayError invalid(String code, String message) {
        return new GatewayError(400, "invalid_request_error", code, message);
    }
}
