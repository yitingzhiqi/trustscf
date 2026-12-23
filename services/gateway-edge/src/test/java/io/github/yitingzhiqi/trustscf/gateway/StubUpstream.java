package io.github.yitingzhiqi.trustscf.gateway;

import java.util.concurrent.atomic.AtomicInteger;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * Stands in for an upstream service: answers every request with a small JSON document that
 * names the service and echoes the path and the identity headers it received.
 */
final class StubUpstream implements AutoCloseable {

    private final DisposableServer server;
    private final AtomicInteger hits = new AtomicInteger();

    StubUpstream(String name) {
        server = HttpServer.create().host("127.0.0.1").port(0)
                .handle((request, response) -> {
                    hits.incrementAndGet();
                    var h = request.requestHeaders();
                    var body = "{\"service\":\"" + name + "\",\"path\":\"" + request.uri()
                            + "\",\"authorization\":\"" + h.get("Authorization", "")
                            + "\",\"cookie\":\"" + h.get("Cookie", "")
                            + "\",\"caller\":\"" + h.get("X-Caller-Id", "")
                            + "\",\"roles\":\"" + h.get("X-Caller-Roles", "")
                            + "\",\"requestId\":\"" + h.get("X-Request-Id", "")
                            + "\",\"traceparent\":\"" + h.get("traceparent", "")
                            + "\",\"baggage\":\"" + h.get("baggage", "") + "\"}";
                    return response.header("Content-Type", "application/json").sendString(Mono.just(body));
                })
                .bindNow();
    }

    String uri() {
        return "http://127.0.0.1:" + server.port();
    }

    int hits() {
        return hits.get();
    }

    @Override
    public void close() {
        server.disposeNow();
    }
}
