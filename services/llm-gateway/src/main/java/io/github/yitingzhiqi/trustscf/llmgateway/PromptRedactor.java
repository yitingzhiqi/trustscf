package io.github.yitingzhiqi.trustscf.llmgateway;

import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Component
final class PromptRedactor {

    static final String DEFAULT_TYPES = "PHONE,ID_CARD,BANK_CARD,EMAIL";
    private static final String HEADER = "X-Gateway-Redactions";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\[(?:PHONE|ID_CARD|BANK_CARD|EMAIL)_[0-9]+\\]");
    private static final Logger log = LoggerFactory.getLogger(PromptRedactor.class);

    private final JsonMapper json;
    private final Set<PiiRules> types;
    private final String cacheSegment;

    PromptRedactor(JsonMapper json,
            @Value("${trustscf.llm-gateway.redaction.enabled:true}") boolean enabled,
            @Value("${trustscf.llm-gateway.redaction.types:" + DEFAULT_TYPES + "}") String configuredTypes) {
        this.json = json;
        this.types = EnumSet.noneOf(PiiRules.class);
        if (!configuredTypes.isBlank()) {
            for (String type : configuredTypes.split(",", -1)) {
                try {
                    types.add(PiiRules.valueOf(type.strip()));
                } catch (IllegalArgumentException ignored) {
                    throw new IllegalArgumentException("Unknown trustscf.llm-gateway.redaction.types value: " + type);
                }
            }
        }
        this.cacheSegment = enabled ? cacheSegment(types) : null;
    }

    Redaction redact(String endpoint, ObjectNode original) {
        if (!ChatRoutes.CHAT.equals(endpoint) || cacheSegment == null) {
            return new Redaction(original, null, Map.of(), Map.of());
        }
        ObjectNode body = original.deepCopy();
        var replacements = new Replacements(reservedPlaceholders(original));
        forEachObject(body.path("messages"), message -> transformMessage(message, replacements::redact, false));
        return new Redaction(body, cacheSegment, Map.copyOf(replacements.originals),
                Map.copyOf(replacements.counts));
    }

    private static String cacheSegment(Set<PiiRules> types) {
        String sorted = types.stream().map(Enum::name).sorted().collect(Collectors.joining(","));
        byte[] digest = CacheKeys.sha256().digest(("redaction-v1:" + sorted).getBytes(StandardCharsets.UTF_8));
        return "chat-r" + HexFormat.of().formatHex(digest, 0, 4);
    }

    private static Set<String> reservedPlaceholders(JsonNode root) {
        var reserved = new HashSet<String>();
        var pending = new ArrayDeque<JsonNode>();
        pending.push(root);
        while (!pending.isEmpty()) {
            JsonNode node = pending.pop();
            if (node.isObject()) {
                for (var field : node.properties()) {
                    reserve(field.getKey(), reserved);
                    pending.push(field.getValue());
                }
            } else if (node.isArray()) {
                node.forEach(pending::push);
            } else if (node.isString()) {
                reserve(node.stringValue(), reserved);
            }
        }
        return reserved;
    }

    private static void reserve(String text, Set<String> reserved) {
        Matcher matcher = PLACEHOLDER.matcher(text);
        while (matcher.find()) {
            reserved.add(matcher.group());
        }
    }

    private static void transformMessage(ObjectNode message, UnaryOperator<String> transform, boolean response) {
        transformString(message, "content", transform);
        forEachObject(message.path("content"), part -> {
            if ("text".equals(part.path("type").asString(""))) {
                transformString(part, "text", transform);
            }
        });
        forEachObject(message.path("tool_calls"), call -> {
            if (call.path("function") instanceof ObjectNode function) {
                transformString(function, "arguments", transform);
            }
        });
        if (response) {
            transformString(message, "reasoning_content", transform);
        }
    }

    private static void forEachObject(JsonNode array, Consumer<ObjectNode> action) {
        if (array.isArray()) {
            for (JsonNode element : array) {
                if (element instanceof ObjectNode object) {
                    action.accept(object);
                }
            }
        }
    }

    private static void transformString(ObjectNode object, String field, UnaryOperator<String> transform) {
        JsonNode node = object.path(field);
        if (node.isString()) {
            String text = node.stringValue();
            String changed = transform.apply(text);
            if (!changed.equals(text)) {
                object.put(field, changed);
            }
        }
    }

    private final class Replacements {
        private final Set<String> reserved;
        private final Map<String, String> placeholders = new HashMap<>();
        private final Map<String, String> originals = new HashMap<>();
        private final Map<String, Integer> counts = new LinkedHashMap<>();
        private final Map<PiiRules, Integer> sequences = new EnumMap<>(PiiRules.class);

        Replacements(Set<String> reserved) {
            this.reserved = reserved;
        }

        String redact(String text) {
            var matches = new TreeMap<Integer, Match>();
            // Resolve overlaps by type priority, then assign numbers in reading order.
            for (PiiRules type : types) {
                Matcher matcher = type.pattern().matcher(text);
                while (matcher.find()) {
                    var before = matches.floorEntry(matcher.start());
                    var after = matches.ceilingEntry(matcher.start());
                    if ((before == null || before.getValue().end() <= matcher.start())
                            && (after == null || matcher.end() <= after.getKey())
                            && type.valid(matcher.group())) {
                        matches.put(matcher.start(), new Match(matcher.end(), type));
                    }
                }
            }
            if (matches.isEmpty()) {
                return text;
            }
            var result = new StringBuilder(text.length());
            int end = 0;
            for (var match : matches.entrySet()) {
                int start = match.getKey();
                result.append(text, end, start);
                end = match.getValue().end();
                String original = text.substring(start, end);
                result.append(placeholders.computeIfAbsent(original, value -> next(match.getValue().type(), value)));
            }
            return result.append(text, end, text.length()).toString();
        }

        private String next(PiiRules type, String original) {
            String placeholder;
            do {
                placeholder = "[" + type.name() + "_" + sequences.merge(type, 1, Integer::sum) + "]";
            } while (reserved.contains(placeholder));
            originals.put(placeholder, original);
            counts.merge(type.name(), 1, Integer::sum);
            return placeholder;
        }
    }

    private record Match(int end, PiiRules type) {
    }

    final class Redaction {
        private final ObjectNode body;
        private final String cacheSegment;
        private final Map<String, String> originals;
        private final Map<String, Integer> counts;

        Redaction(ObjectNode body, String cacheSegment, Map<String, String> originals, Map<String, Integer> counts) {
            this.body = body;
            this.cacheSegment = cacheSegment;
            this.originals = originals;
            this.counts = counts;
        }

        ObjectNode body() {
            return body;
        }

        String cacheSegment() {
            return cacheSegment;
        }

        Map<String, Integer> counts() {
            return counts;
        }

        void setReplyHeader(HttpServletResponse response) {
            if (cacheSegment != null) {
                response.setIntHeader(HEADER, originals.size());
            }
        }

        byte[] restoreReply(HttpServletResponse response, int status, byte[] bytes) {
            if (cacheSegment == null) {
                return bytes;
            }
            setReplyHeader(response);
            return status / 100 == 2 ? restore(bytes) : bytes;
        }

        byte[] restore(byte[] bytes) {
            try {
                JsonNode reply = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(bytes);
                if (!reply.isMissingNode()) {
                    boolean[] changed = {false};
                    forEachObject(reply.path("choices"), choice -> {
                        if (choice.path("message") instanceof ObjectNode message) {
                            transformMessage(message, text -> {
                                String restored = PLACEHOLDER.matcher(text).replaceAll(match ->
                                        Matcher.quoteReplacement(originals.getOrDefault(match.group(), match.group())));
                                changed[0] |= !restored.equals(text);
                                return restored;
                            }, true);
                        }
                    });
                    return changed[0] ? json.writeValueAsBytes(reply) : bytes;
                }
            } catch (JacksonException ignored) {
                // Jackson errors can include excerpts of the response.
            }
            log.atWarn().addKeyValue("event", "redaction_restore_failed").log("LLM gateway could not restore reply");
            return bytes;
        }
    }
}
