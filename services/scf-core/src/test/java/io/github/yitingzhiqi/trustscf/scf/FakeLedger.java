package io.github.yitingzhiqi.trustscf.scf;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stand-in for the ledger service's accept API (T102), on the JDK's built-in HTTP server.
 * State changes deduplicate by key and request id, anchors by key and hash. The server can be
 * switched to 503 to simulate an outage.
 */
public final class FakeLedger implements AutoCloseable {

    /** A state change as first accepted. */
    public record Received(String businessKey, String requestId, String from, String to) {
    }

    public record ReceivedAnchor(String businessKey, String hash) {
    }

    private static final Pattern FIELD = Pattern.compile("\"(businessKey|requestId|from|to|hash)\"\\s*:\\s*\"([^\"]*)\"");

    private final HttpServer server;
    private final Map<String, Long> messageIds = new HashMap<>();
    private final List<Received> accepted = new ArrayList<>();
    private final List<ReceivedAnchor> anchors = new ArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile boolean down;
    private volatile String rejection;

    public FakeLedger() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/api/ledger/state-changes", exchange -> handle(exchange, false));
        server.createContext("/api/ledger/anchors", exchange -> handle(exchange, true));
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void setDown(boolean down) {
        this.down = down;
    }

    /** Answers every write with 409 and this error code; null accepts again. */
    public void setRejection(String errorCode) {
        this.rejection = errorCode;
    }

    public int calls() {
        return calls.get();
    }

    public synchronized List<Received> accepted() {
        return List.copyOf(accepted);
    }

    public synchronized List<ReceivedAnchor> anchors() {
        return List.copyOf(anchors);
    }

    public synchronized void reset() {
        messageIds.clear();
        accepted.clear();
        anchors.clear();
        calls.set(0);
        down = false;
        rejection = null;
    }

    private void handle(HttpExchange exchange, boolean anchor) throws IOException {
        calls.incrementAndGet();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (down) {
            respond(exchange, 503, "{\"status\":503,\"code\":\"COMMON.DEPENDENCY_UNAVAILABLE\"}");
            return;
        }
        String rejected = rejection;
        if (rejected != null) {
            respond(exchange, 409, "{\"status\":409,\"code\":\"" + rejected + "\"}");
            return;
        }
        Map<String, String> fields = new HashMap<>();
        Matcher m = FIELD.matcher(body);
        while (m.find()) {
            fields.put(m.group(1), m.group(2));
        }
        long id;
        boolean duplicate;
        synchronized (this) {
            String businessKey = fields.get("businessKey");
            String key = anchor ? "anchor|" + businessKey + "|" + fields.get("hash")
                    : "state|" + businessKey + "|" + fields.get("requestId");
            duplicate = messageIds.containsKey(key);
            if (!duplicate) {
                messageIds.put(key, (long) messageIds.size() + 1);
                if (anchor) {
                    anchors.add(new ReceivedAnchor(businessKey, fields.get("hash")));
                } else {
                    accepted.add(new Received(businessKey, fields.get("requestId"), fields.get("from"),
                            fields.get("to")));
                }
            }
            id = messageIds.get(key);
        }
        respond(exchange, 202, "{\"messageId\":" + id + ",\"status\":\"PENDING\",\"duplicate\":" + duplicate + "}");
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", status >= 400 ? "application/problem+json" : "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
