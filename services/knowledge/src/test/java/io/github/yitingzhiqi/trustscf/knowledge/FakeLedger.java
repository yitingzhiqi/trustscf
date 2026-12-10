package io.github.yitingzhiqi.trustscf.knowledge;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stand-in for the ledger service's anchor and verification endpoints (T102), on the JDK's built-in
 * HTTP server. Anchors behave like the chain: idempotent by (key, hash), 409 for another hash under
 * the same key. Can be switched to 503 to simulate an outage.
 */
public final class FakeLedger implements AutoCloseable {

    private static final Pattern FIELD = Pattern.compile("\"(businessKey|hash)\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern VERIFY = Pattern.compile("/api/ledger/anchors/([^/]+)/verification");

    private final HttpServer server;
    private final Map<String, String> anchors = new ConcurrentHashMap<>();
    private final AtomicInteger verifications = new AtomicInteger();
    private final AtomicInteger anchorCalls = new AtomicInteger();
    private final AtomicInteger messageIds = new AtomicInteger();
    private volatile boolean down;

    public FakeLedger() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/api/ledger/anchors", this::handle);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void setDown(boolean down) {
        this.down = down;
    }

    public int verifications() {
        return verifications.get();
    }

    public int anchorCalls() {
        return anchorCalls.get();
    }

    /** The hash anchored under {@code businessKey}, lower-case hex, or null. */
    public String anchored(String businessKey) {
        return anchors.get(businessKey);
    }

    /** Removes an anchor, as if it had not been delivered to the chain yet. */
    public void forget(String businessKey) {
        anchors.remove(businessKey);
    }

    /** Anchors directly, as another party would have done through the real API. */
    public void anchor(String businessKey, String hashHex) {
        anchors.putIfAbsent(businessKey, hashHex.toLowerCase(Locale.ROOT));
    }

    private void handle(HttpExchange exchange) throws IOException {
        if (down) {
            respond(exchange, 503, "{\"status\":503,\"code\":\"LEDGER.CHAIN_UNAVAILABLE\"}");
            return;
        }
        String path = exchange.getRequestURI().getRawPath();
        if ("POST".equals(exchange.getRequestMethod()) && path.equals("/api/ledger/anchors")) {
            anchorCalls.incrementAndGet();
            Map<String, String> fields = new HashMap<>();
            Matcher m = FIELD.matcher(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            while (m.find()) {
                fields.put(m.group(1), m.group(2));
            }
            String key = fields.get("businessKey");
            String hash = fields.get("hash").toLowerCase(Locale.ROOT);
            String existing = anchors.putIfAbsent(key, hash);
            if (existing != null && !existing.equals(hash)) {
                respond(exchange, 409, "{\"status\":409,\"code\":\"LEDGER.HASH_CONFLICT\"}");
                return;
            }
            respond(exchange, 200, "{\"messageId\":" + messageIds.incrementAndGet() + ",\"status\":\"SUCCEEDED\","
                    + "\"duplicate\":" + (existing != null) + "}");
            return;
        }
        Matcher verify = VERIFY.matcher(path);
        if ("GET".equals(exchange.getRequestMethod()) && verify.matches()) {
            verifications.incrementAndGet();
            String key = URLDecoder.decode(verify.group(1), StandardCharsets.UTF_8);
            String query = exchange.getRequestURI().getRawQuery();
            String given = query.substring(query.indexOf("hash=") + 5).toLowerCase(Locale.ROOT);
            String onChain = anchors.get(key);
            String body = onChain == null
                    ? "{\"status\":\"NOT_ANCHORED\",\"onChainHash\":null}"
                    : "{\"status\":\"" + (onChain.equals(given) ? "MATCH" : "MISMATCH") + "\",\"onChainHash\":\""
                            + onChain + "\"}";
            respond(exchange, 200, body);
            return;
        }
        respond(exchange, 404, "{\"status\":404}");
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
