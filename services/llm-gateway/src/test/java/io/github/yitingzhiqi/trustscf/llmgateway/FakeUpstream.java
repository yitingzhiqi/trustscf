package io.github.yitingzhiqi.trustscf.llmgateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class FakeUpstream implements AutoCloseable {

    static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    record Request(String path, String authorization, String callerId, String traceparent, JsonNode body) {
    }

    record Reply(int status, String contentType, String retryAfter, String body, int delayMillis) {
        static Reply json(int status, String body) {
            return new Reply(status, "application/json", null, body, 0);
        }
    }

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;
    private final List<Request> requests = new CopyOnWriteArrayList<>();

    FakeUpstream(Function<Request, Reply> script) {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        server.setExecutor(executor);
        server.createContext("/", exchange -> respond(exchange, script));
        server.start();
    }

    private void respond(HttpExchange exchange, Function<Request, Reply> script) throws IOException {
        try (exchange) {
            var headers = exchange.getRequestHeaders();
            Request request = new Request(exchange.getRequestURI().getPath(), headers.getFirst("Authorization"),
                    headers.getFirst("X-Caller-Id"), headers.getFirst("traceparent"), JSON.readTree(exchange.getRequestBody()));
            requests.add(request);
            Reply reply = script.apply(request);
            exchange.getResponseHeaders().set("Content-Type", reply.contentType());
            if (reply.retryAfter() != null) {
                exchange.getResponseHeaders().set("Retry-After", reply.retryAfter());
            }
            byte[] payload = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(reply.status(), payload.length);
            try {
                Thread.sleep(reply.delayMillis());
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return;
            }
            exchange.getResponseBody().write(payload);
        }
    }

    String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    List<Request> requests() {
        return List.copyOf(requests);
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
