package io.github.yitingzhiqi.trustscf.keydemo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;

/** A chat endpoint that checks the bearer key on arrival, like a model vendor, and counts what each key was used for. */
final class FakeVendor implements AutoCloseable {

    /** A request whose body contains this takes {@link #SLOW_MILLIS} to answer. */
    static final String SLOW = "slow-request";
    static final int SLOW_MILLIS = 3000;

    private static final String ANSWER = """
            {"object":"chat.completion","choices":[{"index":0,"finish_reason":"stop",\
            "message":{"role":"assistant","content":"ok"}}],\
            "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""";

    private final Set<String> validKeys = ConcurrentHashMap.newKeySet();
    private final Map<String, LongAdder> accepted = new ConcurrentHashMap<>();
    private final LongAdder rejected = new LongAdder();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;

    FakeVendor() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/", this::answer);
        server.start();
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            String header = String.valueOf(exchange.getRequestHeaders().getFirst("Authorization"));
            String key = header.startsWith("Bearer ") ? header.substring(7) : "";
            boolean valid = validKeys.contains(key);
            if (valid) {
                accepted.computeIfAbsent(key, ignored -> new LongAdder()).increment();
            } else {
                rejected.increment();
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Thread.sleep(body.contains(SLOW) ? SLOW_MILLIS : 20);
            byte[] reply = (valid ? ANSWER : "{\"error\":{\"code\":\"invalid_api_key\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(valid ? 200 : 401, reply.length);
            exchange.getResponseBody().write(reply);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void create(String key) {
        validKeys.add(key);
    }

    void revoke(String key) {
        validKeys.remove(key);
    }

    long accepted(String key) {
        LongAdder count = accepted.get(key);
        return count == null ? 0 : count.sum();
    }

    long rejected() {
        return rejected.sum();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
