package io.github.yitingzhiqi.trustscf.pc2;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;

import tools.jackson.databind.node.ObjectNode;

final class Stub {
    private Stub() {
    }

    static HttpServer start(int port) throws IOException {
        return start(port, () -> ThreadLocalRandom.current().nextInt(200, 401));
    }

    static HttpServer start(int port, IntSupplier delay) throws IOException {
        var server = HttpTool.server(port);
        server.createContext("/chat/completions", exchange -> respond(exchange, true, delay));
        server.createContext("/embeddings", exchange -> respond(exchange, false, delay));
        server.start();
        return server;
    }

    private static void respond(HttpExchange exchange, boolean chat, IntSupplier delay) throws IOException {
        try (exchange) {
            String path = chat ? "/chat/completions" : "/embeddings";
            if (!path.equals(exchange.getRequestURI().getPath())) {
                HttpTool.send(exchange, 404, Pc2.JSON.createObjectNode().put("error", "not found"));
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                HttpTool.send(exchange, 405, Pc2.JSON.createObjectNode().put("error", "POST required"));
                return;
            }
            var request = Pc2.JSON.readTree(exchange.getRequestBody());
            try {
                Thread.sleep(delay.getAsInt());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }

            ObjectNode response = Pc2.JSON.createObjectNode().put("model", request.path("model").asString());
            var usage = response.putObject("usage").put("prompt_tokens", 3);
            if (chat) {
                response.put("id", "chatcmpl-pc2").put("object", "chat.completion")
                        .put("created", System.currentTimeMillis() / 1000);
                response.putArray("choices").addObject().put("index", 0).put("finish_reason", "stop")
                        .putObject("message").put("role", "assistant").put("content", "PC-2 synthetic response");
                usage.put("completion_tokens", 4).put("total_tokens", 7);
            } else {
                response.put("object", "list").putArray("data").addObject().put("object", "embedding")
                        .put("index", 0).putArray("embedding").add(0.1).add(0.2).add(0.3);
                usage.put("total_tokens", 3);
            }
            HttpTool.send(exchange, 200, response);
        }
    }
}
