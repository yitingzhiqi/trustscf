package io.github.yitingzhiqi.trustscf.pc2;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;

final class HttpTool {
    private HttpTool() {
    }

    static HttpServer server(int port) throws IOException {
        var server = HttpServer.create(new InetSocketAddress(port), 128);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/health", exchange -> {
            try (exchange) {
                send(exchange, 200, Pc2.JSON.createObjectNode().put("status", "UP"));
            }
        });
        return server;
    }

    static void waitFor(List<String> addresses) throws IOException, InterruptedException {
        try (var client = client()) {
            for (String address : addresses) {
                var request = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(2)).GET().build();
                long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
                while (!healthy(client, request)) {
                    if (System.nanoTime() >= deadline) {
                        throw new IOException("Timed out waiting for " + address);
                    }
                    Thread.sleep(Duration.ofSeconds(2));
                }
            }
        }
    }

    static void reset(String address) throws IOException, InterruptedException {
        try (var client = client()) {
            var request = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"reset\"}")).build();
            if (!healthy(client, request)) {
                throw new IOException("Could not reset coordinator state");
            }
        }
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).proxy(HttpClient.Builder.NO_PROXY).build();
    }

    private static boolean healthy(HttpClient client, HttpRequest request) throws InterruptedException {
        try {
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException unavailable) {
            return false;
        }
    }

    static void send(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] bytes = Pc2.JSON.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
