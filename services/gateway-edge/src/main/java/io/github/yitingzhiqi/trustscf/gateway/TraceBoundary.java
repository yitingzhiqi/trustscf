package io.github.yitingzhiqi.trustscf.gateway;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.handler.TracingObservationHandler.TracingContext;
import org.springframework.http.server.reactive.HttpHandler;
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory;
import org.springframework.http.server.reactive.observation.ServerRequestObservationContext;
import org.springframework.web.server.ServerWebExchange;

/**
 * Every trace starts at this gateway (ADR-0038). Trace headers sent by a client are dropped before the server
 * observation reads them; otherwise anyone could write into an existing trace or switch sampling off for their
 * own requests. A {@code WebFilter} would be too late: the observation wraps all of them.
 */
public class TraceBoundary implements HttpHandlerDecoratorFactory {

    @Override
    public HttpHandler apply(HttpHandler next) {
        return (request, response) -> next.handle(request.mutate().headers(headers -> {
            headers.remove("traceparent");
            headers.remove("tracestate");
            headers.remove("baggage");
        }).build(), response);
    }

    /** The trace id of this exchange, or {@code null} when it is not traced. */
    static String traceId(ServerWebExchange exchange) {
        return ServerRequestObservationContext.findCurrent(exchange.getAttributes())
                .map(context -> context.<TracingContext>get(TracingContext.class))
                .map(TracingContext::getSpan)
                .map(Span::context)
                .map(context -> context.traceId())
                .orElse(null);
    }
}
