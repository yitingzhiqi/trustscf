package io.github.yitingzhiqi.trustscf.mcp;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.function.UnaryOperator;

/** Stands in for all five services: canned answers by path, and a record of what was asked and as whom. */
final class StubServices implements AutoCloseable {

    record Recorded(String method, String path, String caller, String roles, String requestId, String body) {
    }

    record Reply(int status, String body) {
    }

    private final HttpServer server;
    private final List<Recorded> requests = new ArrayList<>();
    private final Map<String, UnaryOperator<String>> bodies = new ConcurrentHashMap<>();
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();

    StubServices() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            var headers = exchange.getRequestHeaders();
            String path = exchange.getRequestURI().getRawPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            synchronized (requests) {
                requests.add(new Recorded(exchange.getRequestMethod(), path, headers.getFirst("X-Caller-Id"),
                        headers.getFirst("X-Caller-Roles"), headers.getFirst("X-Request-Id"), body));
            }
            // Looked up decoded: a client may send the colon of a business key as %3A.
            String key = exchange.getRequestURI().getPath();
            Reply reply = replies.getOrDefault(key, new Reply(404, "{\"detail\":\"secret upstream detail\"}"));
            UnaryOperator<String> computed = bodies.get(key);
            if (computed != null) {
                reply = new Reply(200, computed.apply(body));
            }
            byte[] out = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void answer(String path, int status, String body) {
        replies.put(path, new Reply(status, body));
    }

    /** An answer that depends on the request body, e.g. a search. */
    void answer(String path, UnaryOperator<String> body) {
        bodies.put(path, body);
    }

    List<Recorded> requests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

    void reset() {
        synchronized (requests) {
            requests.clear();
        }
        replies.clear();
        bodies.clear();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
