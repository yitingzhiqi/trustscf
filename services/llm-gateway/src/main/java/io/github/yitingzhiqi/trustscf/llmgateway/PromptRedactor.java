package io.github.yitingzhiqi.trustscf.llmgateway;

import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Component
final class PromptRedactor {

    static final String DEFAULT_TYPES = "PHONE,ID_CARD,CREDIT_CODE,BANK_CARD,EMAIL";
    private static final String HEADER = "X-Gateway-Redactions";
    private static final Pattern PLACEHOLDER = Pattern.compile(Arrays.stream(PiiRules.values())
            .map(Enum::name).collect(Collectors.joining("|", "\\[(?:", ")_[0-9]+(?:_SAME_VALUE_OTHER_FORMAT_[0-9]+)?\\]")));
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
        transformString(body, "user", replacements::redact);
        forEachObject(body.path("messages"),
                message -> transformMessage(message, replacements::redact, replacements::redactArguments));
        transformStrings(body.path("tools"), replacements::redact);
        transformStrings(body.path("response_format"), replacements::redact);
        return new Redaction(body, cacheSegment, Map.copyOf(replacements.originals),
                Map.copyOf(replacements.counts));
    }

    private static String cacheSegment(Set<PiiRules> types) {
        String sorted = types.stream().map(Enum::name).sorted().collect(Collectors.joining(","));
        byte[] digest = CacheKeys.sha256().digest(("redaction-v3:" + sorted).getBytes(StandardCharsets.UTF_8));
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

    private static void transformMessage(ObjectNode message, UnaryOperator<String> text,
            UnaryOperator<String> arguments) {
        transformString(message, "content", text);
        forEachObject(message.path("content"), part -> {
            switch (part.path("type").asString("")) {
                case "text" -> transformString(part, "text", text);
                case "refusal" -> transformString(part, "refusal", text);
                default -> { }
            }
        });
        transformString(message, "reasoning_content", text);
        transformString(message, "refusal", text);
        forEachObject(message.path("tool_calls"), call -> transformArguments(call.path("function"), arguments));
        transformArguments(message.path("function_call"), arguments);
    }

    private static void transformArguments(JsonNode function, UnaryOperator<String> transform) {
        if (function instanceof ObjectNode object) {
            transformString(object, "arguments", transform);
        }
    }

    /** Rewrites every string value below a schema. Names stay: vendors restrict their characters. */
    private static void transformStrings(JsonNode root, UnaryOperator<String> transform) {
        var pending = new ArrayDeque<JsonNode>();
        pending.push(root);
        while (!pending.isEmpty()) {
            JsonNode node = pending.pop();
            if (node instanceof ObjectNode object) {
                for (String field : List.copyOf(object.propertyNames())) {
                    if (!"name".equals(field)) {
                        transformString(object, field, transform);
                    }
                    pending.push(object.path(field));
                }
            } else if (node instanceof ArrayNode array) {
                for (int i = 0; i < array.size(); i++) {
                    JsonNode element = array.get(i);
                    if (element.isString()) {
                        array.set(i, transform.apply(element.stringValue()));
                    } else {
                        pending.push(element);
                    }
                }
            }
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
        private final Map<PiiRules, Map<String, String>> firstSpellings = new EnumMap<>(PiiRules.class);

        Replacements(Set<String> reserved) {
            this.reserved = reserved;
        }

        String redact(String text) {
            return replace(text, find(text), Set.of());
        }

        /**
         * Tool-call arguments are JSON, and vendors reject a call whose arguments no longer parse. An
         * identifier sent as a bare number therefore becomes a quoted placeholder.
         */
        String redactArguments(String text) {
            var matches = find(text);
            if (matches.isEmpty() || !isJson(text)) {
                return replace(text, matches, Set.of());
            }
            var bare = new HashSet<Integer>();
            boolean inString = false;
            int position = 0;
            for (var entry : List.copyOf(matches.entrySet())) {
                int start = entry.getKey();
                for (; position < start; position++) {
                    char current = text.charAt(position);
                    if (inString && current == '\\') {
                        position++;
                    } else if (current == '"') {
                        inString = !inString;
                    }
                }
                if (!inString) {
                    if (isWholeNumber(text, start, entry.getValue().end())) {
                        bare.add(start);
                    } else {
                        // Part of a decimal, negative or exponent number, so not an identifier.
                        matches.remove(start);
                    }
                }
            }
            return replace(text, matches, bare);
        }

        private TreeMap<Integer, Match> find(String text) {
            var matches = new TreeMap<Integer, Match>();
            // Resolve overlaps by type priority, then assign numbers in reading order.
            for (PiiRules type : types) {
                for (Pattern pattern : type.patterns()) {
                    Matcher matcher = pattern.matcher(text);
                    int from = 0;
                    while (from <= text.length() && matcher.find(from)) {
                        var before = matches.floorEntry(matcher.start());
                        var after = matches.ceilingEntry(matcher.start());
                        if ((before == null || before.getValue().end() <= matcher.start())
                                && (after == null || matcher.end() <= after.getKey())
                                && type.valid(matcher.group())) {
                            matches.put(matcher.start(), new Match(matcher.end(), type));
                            from = matcher.end();
                        } else {
                            // A rejected group of digits can hide a valid one that starts inside it.
                            from = matcher.start() + 1;
                        }
                    }
                }
            }
            return matches;
        }

        private String replace(String text, TreeMap<Integer, Match> matches, Set<Integer> quoted) {
            if (matches.isEmpty()) {
                return text;
            }
            var result = new StringBuilder(text.length());
            int end = 0;
            for (var match : matches.entrySet()) {
                int start = match.getKey();
                String quote = quoted.contains(start) ? "\"" : "";
                result.append(text, end, start);
                end = match.getValue().end();
                String original = text.substring(start, end);
                result.append(quote)
                        .append(placeholders.computeIfAbsent(original, value -> next(match.getValue().type(), value)))
                        .append(quote);
            }
            return result.append(text, end, text.length()).toString();
        }

        private boolean isJson(String text) {
            try {
                return !json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text)
                        .isMissingNode();
            } catch (JacksonException ignored) {
                return false;
            }
        }

        private static boolean isWholeNumber(String text, int start, int end) {
            return (start == 0 || "+-.eE".indexOf(text.charAt(start - 1)) < 0)
                    && (end == text.length() || "+-.eE".indexOf(text.charAt(end)) < 0);
        }

        /**
         * Another spelling of an identifier seen before becomes {@code [PHONE_1_SAME_VALUE_OTHER_FORMAT_2]}. It has to differ from
         * {@code [PHONE_1]} to be restored as written, but the model must still see that both are the same one.
         */
        private String next(PiiRules type, String original) {
            var spellings = firstSpellings.computeIfAbsent(type, key -> new HashMap<>());
            String canonical = type.canonical(original);
            String first = spellings.get(canonical);
            String placeholder;
            if (first == null) {
                do {
                    placeholder = "[" + type.name() + "_" + sequences.merge(type, 1, Integer::sum) + "]";
                } while (reserved.contains(placeholder));
                spellings.put(canonical, placeholder);
            } else {
                int format = 2;
                do {
                    placeholder = first.substring(0, first.length() - 1) + "_SAME_VALUE_OTHER_FORMAT_" + format++ + "]";
                } while (reserved.contains(placeholder) || originals.containsKey(placeholder));
            }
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

        /** What each placeholder stands for. */
        Map<String, String> originals() {
            return originals;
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
                            UnaryOperator<String> restore = text -> {
                                String restored = PLACEHOLDER.matcher(text).replaceAll(match ->
                                        Matcher.quoteReplacement(originals.getOrDefault(match.group(), match.group())));
                                changed[0] |= !restored.equals(text);
                                return restored;
                            };
                            transformMessage(message, restore, restore);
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
