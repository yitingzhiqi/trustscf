package io.github.yitingzhiqi.trustscf.riskagent;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** A local HTTP server standing in for a model vendor or scf-core: records requests, replays scripted answers. */
public final class FakeHttp implements AutoCloseable {

    /** @param query the raw (still encoded) query string, or {@code null} */
    public record Recorded(String method, String path, Map<String, List<String>> headers, String body, String query) {
        /** The decoded value of one query parameter, or {@code null}. */
        public String param(String name) {
            if (query == null) {
                return null;
            }
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                String key = java.net.URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                if (key.equals(name)) {
                    return eq < 0 ? "" : java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                }
            }
            return null;
        }

        public String header(String name) {
            for (var e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name)) {
                    return e.getValue().getFirst();
                }
            }
            return null;
        }
    }

    public record Reply(int status, String body) {
        public static Reply ok(String body) {
            return new Reply(200, body);
        }
    }

    private final HttpServer server;
    private final List<Recorded> requests = Collections.synchronizedList(new ArrayList<>());
    private final ConcurrentLinkedDeque<Function<Recorded, Reply>> script = new ConcurrentLinkedDeque<>();
    private volatile Function<Recorded, Reply> fallback = r -> new Reply(500, "{\"error\":\"unscripted\"}");

    public FakeHttp() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Recorded rec = new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    Map.copyOf(exchange.getRequestHeaders()), body,
                    exchange.getRequestURI().getRawQuery());
            requests.add(rec);
            Function<Recorded, Reply> next = script.pollFirst();
            Reply reply = (next != null ? next : fallback).apply(rec);
            byte[] out = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    public String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    public FakeHttp then(Reply reply) {
        script.addLast(r -> reply);
        return this;
    }

    public FakeHttp always(Function<Recorded, Reply> reply) {
        fallback = reply;
        return this;
    }

    public List<Recorded> requests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

    public void reset() {
        requests.clear();
        script.clear();
        fallback = r -> new Reply(500, "{\"error\":\"unscripted\"}");
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ---- canned OpenAI-protocol (Qwen) answers ----

    public static String chatAnswer(String text) {
        return """
                {"id":"chatcmpl-1","object":"chat.completion","created":1765300000,"model":"qwen-plus",
                 "choices":[{"index":0,"message":{"role":"assistant","content":%s},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":100,"completion_tokens":30,"total_tokens":130}}
                """.formatted(quote(text));
    }

    public static String toolCall(String id, String name, String argumentsJson) {
        return """
                {"id":"chatcmpl-2","object":"chat.completion","created":1765300000,"model":"qwen-plus",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[
                   {"id":%s,"type":"function","function":{"name":%s,"arguments":%s}}]},"finish_reason":"tool_calls"}],
                 "usage":{"prompt_tokens":80,"completion_tokens":20,"total_tokens":100}}
                """.formatted(quote(id), quote(name), quote(argumentsJson));
    }

    public static final String RECEIVABLE_42 = """
            {"id":"42","receivableNo":"AR-2026-0042","orderId":"41","creditorId":"SUPPLIER:001",
             "debtorId":"BUYER:001","amount":100000.00,"currency":"CNY","dueDate":"2027-03-01",
             "status":"CONFIRMED","version":2,"createdAt":"2026-12-01T00:00:00Z","updatedAt":"2026-12-02T00:00:00Z"}
            """;

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
