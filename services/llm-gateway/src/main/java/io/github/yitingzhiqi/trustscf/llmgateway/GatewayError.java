package io.github.yitingzhiqi.trustscf.llmgateway;

final class GatewayError extends RuntimeException {

    private final int status;
    private final String type;
    private final String code;

    GatewayError(int status, String type, String code, String message) {
        super(message);
        this.status = status;
        this.type = type;
        this.code = code;
    }

    int status() { return status; }
    String type() { return type; }
    String code() { return code; }

    static GatewayError invalid(String code, String message) {
        return new GatewayError(400, "invalid_request_error", code, message);
    }
}
