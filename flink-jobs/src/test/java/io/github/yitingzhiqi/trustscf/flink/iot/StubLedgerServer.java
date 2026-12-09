package io.github.yitingzhiqi.trustscf.flink.iot;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-process HTTP server with the ledger's documented anchor API (services/ledger/README.md): 200
 * SUCCEEDED, a repeat answers 200 with {@code duplicate: true}, another hash under the key answers 409
 * {@code LEDGER.HASH_CONFLICT}. Scripted failures ({@link #failNext}) come first.
 */
final class StubLedgerServer implements AutoCloseable {

    final Map<String, String> anchors = new ConcurrentHashMap<>();
    final AtomicInteger requests = new AtomicInteger();
    private final Deque<int[]> scripted = new ArrayDeque<>();
    private final AtomicLong ids = new AtomicLong();
    private final HttpServer server;

    StubLedgerServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/ledger/anchors", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    synchronized void failNext(int status, int times) {
        for (int i = 0; i < times; i++) {
            scripted.add(new int[] {status});
        }
    }

    private void handle(HttpExchange ex) throws IOException {
        requests.incrementAndGet();
        int[] scriptedStatus;
        synchronized (this) {
            scriptedStatus = scripted.poll();
        }
        if (scriptedStatus != null) {
            reply(ex, scriptedStatus[0], "{\"code\":\"SCRIPTED\"}");
            return;
        }
        String path = ex.getRequestURI().getPath();
        if ("POST".equals(ex.getRequestMethod()) && path.equals("/api/ledger/anchors")) {
            JsonNode body = Readings.MAPPER.readTree(ex.getRequestBody().readAllBytes());
            String key = body.get("businessKey").asText();
            String hash = body.get("hash").asText();
            String existing = anchors.putIfAbsent(key, hash);
            if (existing != null && !existing.equals(hash)) {
                reply(ex, 409, "{\"status\":409,\"code\":\"LEDGER.HASH_CONFLICT\"}");
                return;
            }
            reply(ex, 200, "{\"messageId\":" + ids.incrementAndGet() + ",\"kind\":\"ANCHOR\",\"businessKey\":\""
                    + key + "\",\"hash\":\"" + hash + "\",\"status\":\"SUCCEEDED\",\"attempts\":1,\"txHash\":\"0xabc\","
                    + "\"blockNumber\":7,\"applied\":" + (existing == null) + ",\"duplicate\":" + (existing != null)
                    + "}");
        } else if ("GET".equals(ex.getRequestMethod()) && path.endsWith("/verification")) {
            String key = path.substring("/api/ledger/anchors/".length(), path.length() - "/verification".length());
            String hash = ex.getRequestURI().getQuery().replace("hash=", "");
            String onChain = anchors.get(key);
            String status = onChain == null ? "NOT_ANCHORED" : onChain.equals(hash) ? "MATCH" : "MISMATCH";
            reply(ex, 200, "{\"status\":\"" + status + "\",\"onChainHash\":"
                    + (onChain == null ? "null" : "\"" + onChain + "\"") + "}");
        } else {
            reply(ex, 404, "{}");
        }
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
