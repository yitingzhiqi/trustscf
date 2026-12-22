package io.github.yitingzhiqi.trustscf.llmgateway;

import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One streamed chat answer (T622, ADR-0046): passes the vendor's chunks on as they arrive, and adds them up to the
 * completion a request without {@code stream} would have got, which billing, quotas and the cache then use as usual.
 *
 * <p>Nothing is sent to the caller before the vendor's first chunk, so until then the gateway can still fall back to
 * another vendor or answer with an HTTP error. A caller that disconnects does not end the vendor call: the answer is
 * paid for either way, and only its last chunk says how much.
 */
final class ChatStream {

    static final String FIELD = "stream";
    static final String OPTIONS = "stream_options";
    private static final String INCLUDE_USAGE = "include_usage";

    private final JsonMapper json;
    private final HttpServletResponse response;
    private final PromptRedactor.Redaction redaction;
    private final StreamRestorer restorer;
    private final boolean usageWanted;
    private final CompletionAssembler assembler = new CompletionAssembler();
    private final long created = System.nanoTime();
    private Runnable beforeStart = () -> { };
    private Long firstChunkMs;
    private boolean callerGone;

    ChatStream(JsonMapper json, HttpServletResponse response, ObjectNode request, PromptRedactor.Redaction redaction) {
        this.json = json;
        this.response = response;
        this.redaction = redaction;
        this.restorer = new StreamRestorer(redaction.originals());
        this.usageWanted = request.path(OPTIONS).path(INCLUDE_USAGE).asBoolean(false);
    }

    static boolean requested(ObjectNode body) {
        return body.path(FIELD).isBoolean() && body.path(FIELD).booleanValue();
    }

    /** Vendors report usage on a stream only when asked, and the gateway always needs it. */
    static void askForUsage(ObjectNode body) {
        ObjectNode options = body.path(OPTIONS) instanceof ObjectNode given ? given : body.putObject(OPTIONS);
        options.put(INCLUDE_USAGE, true);
    }

    static void askForWholeAnswer(ObjectNode body) {
        body.remove(FIELD);
        body.remove(OPTIONS);
    }

    /** Runs right before the response is committed, the last moment to set headers. */
    void beforeStart(Runnable action) {
        beforeStart = action;
    }

    boolean started() {
        return firstChunkMs != null;
    }

    Long firstChunkMs() {
        return firstChunkMs;
    }

    boolean callerGone() {
        return callerGone;
    }

    /** False when a chunk held something the assembled completion leaves out, which must not be cached. */
    boolean lossless() {
        return assembler.lossless();
    }

    /**
     * Reads the vendor's event stream to its end.
     *
     * @return the assembled completion, still holding the placeholders of redacted values
     * @throws GatewayError when the stream breaks off, reports an error, or is not what it should be
     * @throws IOException when reading from the vendor fails
     */
    byte[] relay(InputStream upstream, int limit) throws IOException {
        var lines = new BufferedReader(new InputStreamReader(new Limited(upstream, limit), StandardCharsets.UTF_8));
        var data = new StringBuilder();
        String line;
        while ((line = lines.readLine()) != null) {
            if (line.startsWith("data:")) {
                if (!data.isEmpty()) {
                    data.append('\n');
                }
                data.append(line, line.startsWith("data: ") ? 6 : 5, line.length());
            } else if (line.isEmpty() && !data.isEmpty()) {
                String event = data.toString();
                data.setLength(0);
                if (event.strip().equals("[DONE]")) {
                    break;
                }
                chunk(event);
            }
        }
        if (!assembler.finished()) {
            throw broken();
        }
        send("[DONE]");
        return json.writeValueAsBytes(assembler.completion());
    }

    private void chunk(String event) {
        JsonNode parsed;
        try {
            parsed = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(event);
        } catch (JacksonException ignored) {
            // Jackson errors can include excerpts of the answer.
            throw invalid();
        }
        if (parsed.hasNonNull("error")) {
            throw broken();
        }
        if (!(parsed instanceof ObjectNode chunk) || !(chunk.path("choices") instanceof ArrayNode choices)) {
            throw invalid();
        }
        assembler.add(chunk);
        if (!usageWanted) {
            chunk.remove("usage");
            if (choices.isEmpty()) {
                return;
            }
        }
        restorer.restore(choices);
        send(json.writeValueAsString(chunk));
    }

    /** Sends a whole completion (from the cache, or from a vendor API that is not streamed) as a short stream. */
    void replay(byte[] completion) {
        JsonNode parsed;
        try {
            parsed = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(redaction.restore(completion));
        } catch (JacksonException ignored) {
            throw invalid();
        }
        if (!(parsed.path("choices") instanceof ArrayNode choices) || choices.isEmpty()) {
            throw invalid();
        }
        ObjectNode text = envelope(parsed);
        ObjectNode end = envelope(parsed);
        for (JsonNode choice : choices) {
            var delta = text.withArray("choices").addObject();
            var finish = end.withArray("choices").addObject();
            for (var field : choice.properties()) {
                switch (field.getKey()) {
                    case "message" -> delta.set("delta", numbered(field.getValue()));
                    case "finish_reason" -> finish.set("finish_reason", field.getValue());
                    default -> delta.set(field.getKey(), field.getValue());
                }
            }
            delta.putNull("finish_reason");
            finish.set("index", delta.path("index"));
            finish.putObject("delta");
        }
        send(json.writeValueAsString(text));
        send(json.writeValueAsString(end));
        if (usageWanted && parsed.hasNonNull("usage")) {
            ObjectNode usage = envelope(parsed);
            usage.putArray("choices");
            usage.set("usage", parsed.path("usage"));
            send(json.writeValueAsString(usage));
        }
        send("[DONE]");
    }

    private ObjectNode envelope(JsonNode completion) {
        ObjectNode chunk = json.createObjectNode();
        for (String field : new String[] {"id", "created", "model"}) {
            if (completion.has(field)) {
                chunk.set(field, completion.get(field));
            }
        }
        return chunk.put("object", "chat.completion.chunk");
    }

    /** In a chunk, unlike in a completion, every tool call carries its position. */
    private static JsonNode numbered(JsonNode message) {
        JsonNode copy = message.deepCopy();
        int index = 0;
        for (JsonNode call : copy.path("tool_calls")) {
            if (call instanceof ObjectNode object) {
                object.put("index", index++);
            }
        }
        return copy;
    }

    /** Ends a stream that has begun. There is no {@code [DONE]}, so a caller cannot take the text for complete. */
    void fail(GatewayError error) {
        send(json.writeValueAsString(errorBody(error)));
    }

    static Map<String, Map<String, String>> errorBody(GatewayError error) {
        return Map.of("error", Map.of("message", error.getMessage(), "type", error.type(), "code", error.code()));
    }

    private void send(String data) {
        if (!started()) {
            firstChunkMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - created);
            beforeStart.run();
            redaction.setReplyHeader(response);
            response.setStatus(200);
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8");
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
            // Reverse proxies such as nginx would otherwise collect the chunks.
            response.setHeader("X-Accel-Buffering", "no");
        }
        if (callerGone) {
            return;
        }
        try {
            response.getOutputStream().write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
            response.flushBuffer();
        } catch (IOException ignored) {
            callerGone = true;
        }
    }

    private static GatewayError broken() {
        return new GatewayError(502, "server_error", "upstream_io", "Upstream stream ended early");
    }

    private static GatewayError invalid() {
        return new GatewayError(502, "server_error", "upstream_invalid_response", "Invalid upstream stream");
    }

    private static final class Limited extends FilterInputStream {
        private long left;

        Limited(InputStream in, int limit) {
            super(in);
            left = limit;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            count(value < 0 ? 0 : 1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            count(Math.max(read, 0));
            return read;
        }

        private void count(int read) {
            left -= read;
            if (left < 0) {
                throw new GatewayError(502, "server_error", "upstream_body_too_large",
                        "Upstream response body exceeds the limit");
            }
        }
    }
}
