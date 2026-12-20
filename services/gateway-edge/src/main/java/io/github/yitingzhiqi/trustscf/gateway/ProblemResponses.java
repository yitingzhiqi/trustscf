package io.github.yitingzhiqi.trustscf.gateway;

import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.server.ServerAuthenticationEntryPoint;
import org.springframework.security.web.server.authorization.ServerAccessDeniedHandler;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Writes gateway rejections in the platform's error shape (RFC 9457 + {@code code} +
 * {@code requestId}, ADR-005), so clients handle a 401 from the gateway the same way as an error
 * from any service. The body never says why a token was rejected (expired, bad signature, wrong
 * audience): that detail helps an attacker more than a legitimate client.
 */
final class ProblemResponses {

    private ProblemResponses() {
    }

    static ServerAuthenticationEntryPoint unauthorized() {
        return (exchange, ex) -> {
            exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            return write(exchange, CommonErrorCode.UNAUTHORIZED);
        };
    }

    static ServerAccessDeniedHandler forbidden() {
        return (exchange, ex) -> write(exchange, CommonErrorCode.FORBIDDEN);
    }

    static Mono<Void> write(ServerWebExchange exchange, ErrorCode error) {
        var response = exchange.getResponse();
        var status = HttpStatus.valueOf(error.httpStatus());
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        var body = body(error, RequestIdWebFilter.current(exchange));
        var buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    /** The platform error body for {@code error}; {@code requestId} must be a validated id or null. */
    static String body(ErrorCode error, String requestId) {
        var status = HttpStatus.valueOf(error.httpStatus());
        // Every value here is a constant or a validated request id, so plain concatenation is safe.
        return "{\"type\":\"about:blank\",\"title\":\"" + status.getReasonPhrase() + "\",\"status\":" + status.value()
                + ",\"detail\":\"" + error.defaultMessage() + "\",\"code\":\"" + error.code() + "\",\"requestId\":"
                + (requestId == null ? "null" : "\"" + requestId + "\"") + "}";
    }
}
