package io.github.yitingzhiqi.trustscf.p1demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ApiTest {

    private HttpServer server;
    private URI base;
    private final Map<String, String> seen = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", exchange -> {
            seen.put("key", String.valueOf(exchange.getRequestHeaders().getFirst("Idempotency-Key")));
            seen.put("auth", String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            seen.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().add("Idempotent-Replayed", "true");
            reply(exchange, 200, "{\"id\":\"1\"}");
        });
        server.createContext("/empty", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.createContext("/conflict", exchange -> reply(exchange, 409,
                "{\"code\":\"SCF.ILLEGAL_TRANSITION\",\"detail\":\"not allowed\"}"));
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void sendsIdempotencyKeyBearerAndJsonAndReadsReplayHeader() {
        var reply = new Api().post(base.resolve("/ok"), "run-1-order", Map.of("quantity", 3), "secret-token",
                Set.of(200));

        assertThat(reply.replayed()).isTrue();
        assertThat(reply.body().path("id").asString()).isEqualTo("1");
        assertThat(seen).containsEntry("key", "run-1-order").containsEntry("auth", "Bearer secret-token")
                .containsEntry("body", "{\"quantity\":3}");
    }

    @Test
    void sendsNoCredentialOrKeyUnlessAsked() {
        new Api().post(base.resolve("/ok"), null, null, null, Set.of(200));

        assertThat(seen).containsEntry("key", "null").containsEntry("auth", "null").containsEntry("body", "");
    }

    @Test
    void emptyBodyBecomesEmptyObject() {
        var reply = new Api().get(base.resolve("/empty"), Set.of(204));

        assertThat(reply.body().isEmpty()).isTrue();
        assertThat(reply.replayed()).isFalse();
    }

    @Test
    void unexpectedStatusStopsTheDemoWithTheServiceErrorCode() {
        assertThatThrownBy(() -> new Api().post(base.resolve("/conflict"), "k", null, null, Set.of(200)))
                .isInstanceOf(Api.DemoException.class)
                .hasMessageContaining("409").hasMessageContaining("SCF.ILLEGAL_TRANSITION");
    }

    @Test
    void unreachableServiceIsReportedAsSuch() {
        server.stop(0);

        assertThatThrownBy(() -> new Api().get(base.resolve("/ok"), Set.of(200)))
                .isInstanceOf(Api.DemoException.class).hasMessageContaining("Cannot reach");
    }

    private static void reply(com.sun.net.httpserver.HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
