package io.github.yitingzhiqi.trustscf.gateway;

import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webflux.error.ErrorWebExceptionHandler;
import org.springframework.core.Ordered;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Turns every error raised inside the gateway (no route, rate limit hit, upstream unreachable, bug)
 * into the platform error shape with the same {@code requestId} the client got in
 * {@code X-Request-Id}. An unreachable upstream is 503 {@code COMMON.DEPENDENCY_UNAVAILABLE}, so
 * clients know a retry may help. Upstream hosts and exception messages are never sent back.
 */
class GatewayErrorHandler implements ErrorWebExceptionHandler, Ordered {

    private static final String RATE_LIMIT_HEADER_PREFIX = "X-RateLimit-";

    private static final Logger log = LoggerFactory.getLogger(GatewayErrorHandler.class);

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        if (exchange.getResponse().isCommitted()) {
            return Mono.error(ex);
        }
        var error = classify(ex);
        if (error.httpStatus() >= 500) {
            // Exception type and the request id only: messages can contain upstream addresses.
            log.atWarn().addKeyValue("requestId", RequestIdWebFilter.current(exchange))
                    .addKeyValue("error.type", ex.getClass().getName())
                    .log("gateway error {}", error.code());
        }
        // Drop whatever a half-done exchange left behind, except the rate-limit headers the limiter
        // set before rejecting: clients use them to back off.
        var headers = exchange.getResponse().getHeaders();
        headers.headerNames().stream().filter(name -> !name.regionMatches(true, 0, RATE_LIMIT_HEADER_PREFIX, 0,
                RATE_LIMIT_HEADER_PREFIX.length())).toList().forEach(headers::remove);
        var requestId = RequestIdWebFilter.current(exchange);
        if (requestId != null) {
            exchange.getResponse().getHeaders().set(RequestIdWebFilter.HEADER, requestId);
        }
        return ProblemResponses.write(exchange, error);
    }

    static ErrorCode classify(Throwable ex) {
        for (var cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof UnknownHostException
                    || cause instanceof TimeoutException) {
                return CommonErrorCode.DEPENDENCY_UNAVAILABLE;
            }
        }
        // ResponseStatusException: no route etc.; HttpStatusCodeException: the rate limiter's
        // rejection (throwOnLimit, see RoutesConfig).
        Integer status = ex instanceof ResponseStatusException rse ? Integer.valueOf(rse.getStatusCode().value())
                : ex instanceof HttpStatusCodeException hsce ? Integer.valueOf(hsce.getStatusCode().value()) : null;
        if (status != null) {
            return switch (status) {
                case 400 -> CommonErrorCode.BAD_REQUEST;
                case 404 -> CommonErrorCode.NOT_FOUND;
                case 405 -> CommonErrorCode.METHOD_NOT_ALLOWED;
                case 429 -> CommonErrorCode.TOO_MANY_REQUESTS;
                case 502, 503, 504 -> CommonErrorCode.DEPENDENCY_UNAVAILABLE;
                default -> CommonErrorCode.INTERNAL_ERROR;
            };
        }
        return CommonErrorCode.INTERNAL_ERROR;
    }

    @Override
    public int getOrder() {
        // Ahead of Boot's DefaultErrorWebExceptionHandler (-1).
        return -2;
    }
}
