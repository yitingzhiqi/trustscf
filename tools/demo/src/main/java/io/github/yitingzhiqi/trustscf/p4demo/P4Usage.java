package io.github.yitingzhiqi.trustscf.p4demo;

import static io.github.yitingzhiqi.trustscf.p4demo.P4Demo.check;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;

final class P4Usage {

    private static final BigDecimal QWEN_PLUS_INPUT = new BigDecimal("0.8");
    private static final BigDecimal QWEN_PLUS_OUTPUT = new BigDecimal("2");

    private P4Usage() {
    }

    static long requests(JsonNode items) {
        long requests = 0;
        for (JsonNode item : items) {
            requests += item.path("requests").asLong();
        }
        return requests;
    }

    static void verify(JsonNode usage, Map<String, Integer> expected) {
        JsonNode items = usage.path("items");
        JsonNode totals = usage.path("totals");
        check("H", items.isArray() && totals.isArray(), "usage response needs items and totals arrays");
        Map<String, Long> counts = new HashMap<>();
        Set<String> modelClientModels = new HashSet<>();
        long appHits = 0;
        BigDecimal appSaved = BigDecimal.ZERO;
        for (JsonNode item : items) {
            String caller = item.path("callerId").asString();
            String model = item.path("provider").asString() + "/" + item.path("model").asString();
            counts.merge(caller, item.path("requests").asLong(), Long::sum);
            BigDecimal cost = amount(item, "cost", false);
            BigDecimal saved = amount(item, "savedCost", true);
            if ("demo-app".equals(caller)) {
                appHits += item.path("cacheHits").asLong();
                appSaved = appSaved.add(saved);
            }
            if ("demo-modelclient".equals(caller)) {
                modelClientModels.add(model);
            }
            if ("demo-limited".equals(caller)) {
                check("H", item.path("failures").asLong(-1) == 0, "C billing must exclude the 429");
            }
            if ("demo-fallback".equals(caller)) {
                BigDecimal expectedCost = QWEN_PLUS_INPUT.multiply(BigDecimal.valueOf(item.path("promptTokens").asLong()))
                        .add(QWEN_PLUS_OUTPUT.multiply(BigDecimal.valueOf(item.path("completionTokens").asLong())))
                        .movePointLeft(6);
                check("H", "qwen/qwen-plus".equals(model) && "CNY".equals(item.path("currency").asString())
                        && item.path("priceMissingRequests").asLong(-1) == 0 && cost.signum() > 0
                        && cost.compareTo(expectedCost) == 0,
                        "B fallback must be billed at the served qwen/qwen-plus price in CNY");
            }
            if ("demo-openai".equals(caller)) {
                check("H", "USD".equals(item.path("currency").asString()), "F must have a USD billing row");
            }
        }
        check("H", counts.keySet().equals(expected.keySet()),
                "groups must match callers with actual model requests (demo-admin is query-only)");
        for (var entry : expected.entrySet()) {
            check("H", counts.get(entry.getKey()) == entry.getValue().longValue(),
                    entry.getKey() + " must have " + entry.getValue() + " billed requests");
        }
        check("H", counts.getOrDefault("demo-limited", 0L) == 3, "C must record only the three admitted requests");
        check("H", appHits > 0 && appSaved.signum() > 0, "A must record cache hits and positive savedCost");
        check("E", modelClientModels.equals(Set.of("qwen/qwen-plus", "qwen/text-embedding-v4")),
                "ModelClient must have chat and embedding usage groups");
        Set<String> currencies = new HashSet<>();
        for (JsonNode total : totals) {
            currencies.add(total.path("currency").asString());
            amount(total, "cost", false);
            amount(total, "savedCost", true);
        }
        Set<String> required = expected.containsKey("demo-openai") ? Set.of("CNY", "USD") : Set.of("CNY");
        check("H", currencies.equals(required), "totals currencies must be " + required);
    }

    static BigDecimal amount(JsonNode item, String field, boolean nullable) {
        var value = item.path(field);
        if (nullable && value.isNull()) {
            return BigDecimal.ZERO;
        }
        check("H", value.isString() && value.asString().matches("[0-9]+\\.[0-9]{8}"),
                field + " must be an eight-decimal string" + (nullable ? " or null" : ""));
        return new BigDecimal(value.asString());
    }

    static String format(JsonNode usage) {
        var out = new StringBuilder("Caller | Served model | Currency | Requests | Cache hits | Cost | Saved cost\n");
        for (JsonNode item : usage.path("items")) {
            out.append("%s | %s/%s | %s | %d | %d | %s | %s%n".formatted(
                    item.path("callerId").asString(), item.path("provider").asString(), item.path("model").asString(),
                    item.path("currency").asString(), item.path("requests").asLong(), item.path("cacheHits").asLong(),
                    item.path("cost").asString("-"), item.path("savedCost").asString("-")));
        }
        out.append("/v1/usage totals (gateway only)\n");
        for (JsonNode total : usage.path("totals")) {
            out.append("%s | requests %d | cost %s | saved %s%n".formatted(total.path("currency").asString(),
                    total.path("requests").asLong(), total.path("cost").asString(), total.path("savedCost").asString("-")));
        }
        return out.toString();
    }
}
