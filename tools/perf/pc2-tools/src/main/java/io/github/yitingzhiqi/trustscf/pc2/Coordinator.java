package io.github.yitingzhiqi.trustscf.pc2;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Shared fixture queues for independent k6 VU runtimes. Only driver traffic uses this server. */
final class Coordinator {
    private final Map<String, ArrayDeque<JsonNode>> queues = new HashMap<>();
    private final Map<String, List<JsonNode>> samples = new HashMap<>();
    private final Map<String, Integer> batchCounts = new HashMap<>();
    private int nextDocument;

    static void start(int port) throws IOException {
        var server = HttpTool.server(port);
        var state = new Coordinator();
        server.createContext("/state", state::handle);
        server.start();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod())) {
                HttpTool.send(exchange, 405, Pc2.JSON.createObjectNode());
                return;
            }
            var request = Pc2.JSON.readTree(exchange.getRequestBody());
            HttpTool.send(exchange, 200, apply(request));
        }
    }

    synchronized ObjectNode apply(JsonNode request) {
        ObjectNode response = Pc2.JSON.createObjectNode();
        String key = request.path("key").asString();
        switch (request.required("action").asString()) {
            case "reset" -> {
                queues.clear();
                samples.keySet().removeIf(name -> !name.startsWith("seed-"));
                batchCounts.clear();
                nextDocument = 0;
            }
            case "sample" -> {
                var pool = samples.getOrDefault(key, List.of());
                if (!pool.isEmpty()) {
                    response.set("value", pool.get(ThreadLocalRandom.current().nextInt(pool.size())));
                }
            }
            case "scf-write" -> {
                // Take the replay decision and consume a new fixture in one transaction.
                var pool = samples.getOrDefault("replay-" + key, List.of());
                if (request.path("replay").asBoolean() && !pool.isEmpty()) {
                    response.set("replay", pool.get(ThreadLocalRandom.current().nextInt(pool.size())));
                } else if (!"order".equals(key)) {
                    JsonNode value = take(key);
                    if (value == null) {
                        value = take("backup-" + key);
                        response.put("backup", value != null);
                    }
                    if (value != null) {
                        response.set("value", value);
                    }
                }
            }
            case "recon-document" -> response.put("index", nextDocument++);
            case "recon-run" -> {
                JsonNode value = take("ready");
                if (value != null) {
                    response.set("value", value);
                    response.put("fresh", true);
                } else {
                    var seed = samples.getOrDefault("seed-run", List.of());
                    if (!seed.isEmpty()) {
                        response.set("value", seed.get(ThreadLocalRandom.current().nextInt(seed.size())));
                    }
                }
            }
            case "save" -> {
                request.path("queues").properties().forEach(entry -> enqueue(entry.getKey(), entry.getValue()));
                request.path("samples").properties().forEach(entry -> save(entry.getKey(), entry.getValue()));
                if (request.has("completedBatch")
                        && batchCounts.merge(request.get("completedBatch").asString(), 1, Integer::sum) == 80) {
                    enqueue("ready", request.get("completedBatch"));
                }
            }
            default -> throw new IllegalArgumentException("Unknown coordinator action");
        }
        return response;
    }

    private void save(String key, JsonNode value) {
        var pool = samples.computeIfAbsent(key, unused -> new ArrayList<>());
        // Replays need a pool of previous successes, not the entire request history.
        if (key.startsWith("replay-") && pool.size() >= 512) {
            pool.set(ThreadLocalRandom.current().nextInt(pool.size()), value);
        } else {
            pool.add(value);
        }
    }

    private void enqueue(String key, JsonNode value) {
        queues.computeIfAbsent(key, unused -> new ArrayDeque<>()).add(value);
    }

    private JsonNode take(String key) {
        var queue = queues.get(key);
        return queue == null ? null : queue.poll();
    }
}
