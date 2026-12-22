package io.github.yitingzhiqi.trustscf.llmgateway;

import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

final class CacheKeys {

    private static final JsonMapper CANONICAL_JSON = JsonMapper.builder()
            .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN).build();

    private CacheKeys() {
    }

    static boolean eligible(String endpoint, ObjectNode body) {
        if (!ChatRoutes.CHAT.equals(endpoint)) {
            return true;
        }
        JsonNode temperature = body.path("temperature");
        JsonNode n = body.path("n");
        return temperature.isNumber() && temperature.decimalValue().signum() == 0
                && (n.isMissingNode() || n.isNumber() && n.decimalValue().compareTo(BigDecimal.ONE) == 0);
    }

    static String key(String prefix, String endpoint, String caller, ObjectNode body) {
        return key(prefix, endpoint, caller, body, null);
    }

    static String key(String prefix, String endpoint, String caller, ObjectNode body, String cacheSegment) {
        MessageDigest digest = sha256();
        digest.update("v1\n".getBytes(StandardCharsets.UTF_8));
        var output = new DigestOutputStream(OutputStream.nullOutputStream(), digest);
        // How the answer is delivered does not change it: streamed and whole answers share one entry (ADR-0046).
        ObjectNode question = body;
        if (ChatRoutes.CHAT.equals(endpoint) && (body.has(ChatStream.FIELD) || body.has(ChatStream.OPTIONS))) {
            question = body.deepCopy();
            ChatStream.askForWholeAnswer(question);
        }
        try (JsonGenerator writer = CANONICAL_JSON.createGenerator(output)) {
            writeCanonical(writer, question);
        }
        String endpointName = cacheSegment != null ? cacheSegment
                : ChatRoutes.CHAT.equals(endpoint) ? "chat" : endpoint.substring(1);
        return prefix + ":cache:" + endpointName + ":" + caller + ":" + HexFormat.of().formatHex(digest.digest());
    }

    private static void writeCanonical(JsonGenerator writer, JsonNode node) {
        if (node.isObject()) {
            var fields = new ArrayList<>(node.properties());
            fields.sort(Map.Entry.comparingByKey());
            writer.writeStartObject();
            for (var field : fields) {
                writer.writeName(field.getKey());
                writeCanonical(writer, field.getValue());
            }
            writer.writeEndObject();
        } else if (node.isArray()) {
            writer.writeStartArray();
            for (JsonNode element : node) {
                writeCanonical(writer, element);
            }
            writer.writeEndArray();
        } else if (node.isNumber()) {
            writer.writeNumber(node.decimalValue().stripTrailingZeros());
        } else {
            writer.writeTree(node);
        }
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }
}
