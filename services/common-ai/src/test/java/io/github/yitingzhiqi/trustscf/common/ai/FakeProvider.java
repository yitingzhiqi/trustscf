package io.github.yitingzhiqi.trustscf.common.ai;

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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** A local HTTP server standing in for DashScope or Anthropic: records requests, replays scripted answers. */
final class FakeProvider implements AutoCloseable {

    static final ObjectMapper JSON = JsonMapper.builder().build();

    record Recorded(String method, String path, Map<String, List<String>> headers, JsonNode body) {
        String header(String name) {
            for (var e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name)) {
                    return e.getValue().getFirst();
                }
            }
            return null;
        }
    }

    record Reply(int status, String body, long delayMillis, Map<String, String> headers) {
        Reply(int status, String body, long delayMillis) {
            this(status, body, delayMillis, Map.of());
        }

        Reply with(String header, String value) {
            return new Reply(status, body, delayMillis, Map.of(header, value));
        }

        static Reply ok(String body) {
            return new Reply(200, body, 0);
        }

        static Reply status(int status, String body) {
            return new Reply(status, body, 0);
        }
    }

    private final HttpServer server;
    private final List<Recorded> requests = Collections.synchronizedList(new ArrayList<>());
    private final ConcurrentLinkedDeque<Function<Recorded, Reply>> script = new ConcurrentLinkedDeque<>();
    private volatile Function<Recorded, Reply> fallback = r -> Reply.status(500, "{\"error\":\"unscripted\"}");

    FakeProvider() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            JsonNode body = raw.length == 0 ? null : JSON.readTree(raw);
            Recorded rec = new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    Map.copyOf(exchange.getRequestHeaders()), body);
            requests.add(rec);
            Function<Recorded, Reply> next = script.pollFirst();
            Reply reply = (next != null ? next : fallback).apply(rec);
            if (reply.delayMillis() > 0) {
                try {
                    Thread.sleep(reply.delayMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] out = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("retry-after-ms", "10");
            reply.headers().forEach(exchange.getResponseHeaders()::add);
            try {
                exchange.sendResponseHeaders(reply.status(), out.length);
                exchange.getResponseBody().write(out);
            } catch (IOException ignored) {
                // client gave up (timeout test)
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    String url(String path) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + path;
    }

    FakeProvider then(Function<Recorded, Reply> reply) {
        script.addLast(reply);
        return this;
    }

    FakeProvider then(Reply reply) {
        return then(r -> reply);
    }

    FakeProvider always(Reply reply) {
        fallback = r -> reply;
        return this;
    }

    List<Recorded> requests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ---- canned vendor responses ----

    static String openAiChat(String text, String finishReason, int promptTokens, int completionTokens) {
        return """
                {"id":"chatcmpl-1","object":"chat.completion","created":1765300000,"model":"qwen-plus",
                 "choices":[{"index":0,"message":{"role":"assistant","content":%s},"finish_reason":"%s"}],
                 "usage":{"prompt_tokens":%d,"completion_tokens":%d,"total_tokens":%d}}
                """.formatted(JSON.writeValueAsString(text), finishReason, promptTokens, completionTokens,
                promptTokens + completionTokens);
    }

    static String anthropicMessage(String text, String stopReason, int inputTokens, int outputTokens) {
        return """
                {"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-5-5",
                 "content":[{"type":"text","text":%s}],"stop_reason":"%s","stop_sequence":null,
                 "usage":{"input_tokens":%d,"output_tokens":%d}}
                """.formatted(JSON.writeValueAsString(text), stopReason, inputTokens, outputTokens);
    }

    /** An OpenAI-protocol answer that asks for tools; each call is {name, argumentsJson}. */
    static String openAiToolCalls(int promptTokens, int completionTokens, String[]... calls) {
        StringBuilder tc = new StringBuilder();
        for (int i = 0; i < calls.length; i++) {
            tc.append(i == 0 ? "" : ",").append("""
                    {"id":"call_%d","type":"function","function":{"name":%s,"arguments":%s}}"""
                    .formatted(i + 1, JSON.writeValueAsString(calls[i][0]), JSON.writeValueAsString(calls[i][1])));
        }
        return """
                {"id":"chatcmpl-2","object":"chat.completion","created":1765300000,"model":"qwen-plus",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[%s]},
                 "finish_reason":"tool_calls"}],
                 "usage":{"prompt_tokens":%d,"completion_tokens":%d,"total_tokens":%d}}
                """.formatted(tc, promptTokens, completionTokens, promptTokens + completionTokens);
    }

    /** An Anthropic answer that asks for one tool. */
    static String anthropicToolUse(String id, String name, String inputJson, int inputTokens, int outputTokens) {
        return """
                {"id":"msg_2","type":"message","role":"assistant","model":"claude-haiku-5-5",
                 "content":[{"type":"tool_use","id":%s,"name":%s,"input":%s}],"stop_reason":"tool_use",
                 "stop_sequence":null,"usage":{"input_tokens":%d,"output_tokens":%d}}
                """.formatted(JSON.writeValueAsString(id), JSON.writeValueAsString(name), inputJson, inputTokens,
                outputTokens);
    }

    /** One embedding per input; vector i is filled with (offset + i), indexes listed in reverse order. */
    static Function<Recorded, Reply> openAiEmbeddings(int offset, int dimensionsOverride) {
        return rec -> {
            int n = rec.body().get("input").size();
            int dims = dimensionsOverride > 0 ? dimensionsOverride : rec.body().get("dimensions").asInt();
            StringBuilder data = new StringBuilder();
            for (int i = n - 1; i >= 0; i--) {
                StringBuilder vec = new StringBuilder();
                for (int d = 0; d < dims; d++) {
                    vec.append(d == 0 ? "" : ",").append(offset + i);
                }
                data.append(i == n - 1 ? "" : ",")
                        .append("{\"object\":\"embedding\",\"index\":").append(i)
                        .append(",\"embedding\":[").append(vec).append("]}");
            }
            return Reply.ok("{\"object\":\"list\",\"data\":[" + data + "],\"model\":\"text-embedding-v4\","
                    + "\"usage\":{\"prompt_tokens\":" + (n * 3) + ",\"total_tokens\":" + (n * 3) + "}}");
        };
    }
}
