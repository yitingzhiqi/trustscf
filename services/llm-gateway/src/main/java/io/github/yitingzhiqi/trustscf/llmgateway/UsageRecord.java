package io.github.yitingzhiqi.trustscf.llmgateway;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import tools.jackson.databind.JsonNode;

record UsageRecord(String requestId, LocalDateTime createdAt, LocalDate usageDate, String callerId,
        String endpoint, ModelTarget requested, ModelTarget served, int status, String cache, int attempts,
        Tokens tokens, boolean usageMissing, String currency, BigDecimal inputPrice, BigDecimal outputPrice,
        BigDecimal cost, BigDecimal savedCost, boolean priceMissing, long latencyMs) {

    // MyBatis needs scalar values for a target that was never sent upstream.
    String servedProvider() {
        return served == null ? null : served.provider();
    }

    String servedModel() {
        return served == null ? null : served.model();
    }

    record Tokens(Long prompt, Long completion, Long total) {

        static final Tokens MISSING = new Tokens(null, null, null);
        static final Tokens ZERO = new Tokens(0L, 0L, 0L);

        static Tokens parse(JsonNode usage) {
            if (usage == null || !usage.isObject()) {
                return MISSING;
            }
            Long prompt = count(usage.get("prompt_tokens"));
            Long completion = count(usage.get("completion_tokens"));
            Long total = count(usage.get("total_tokens"));
            if (invalid(usage, "prompt_tokens", prompt) || invalid(usage, "completion_tokens", completion)
                    || invalid(usage, "total_tokens", total)) {
                return MISSING;
            }
            if (prompt != null && completion != null) {
                if (total == null && prompt > Long.MAX_VALUE - completion) {
                    return MISSING;
                }
                return new Tokens(prompt, completion, total == null ? Long.valueOf(prompt + completion) : total);
            }
            Long split = prompt == null ? completion : prompt;
            if (split != null && total != null && !split.equals(total)) {
                return MISSING;
            }
            return split == null && total == null ? MISSING : new Tokens(prompt, completion, total == null ? split : total);
        }

        private static boolean invalid(JsonNode usage, String field, Long count) {
            return usage.get(field) != null && count == null;
        }

        private static Long count(JsonNode value) {
            return value != null && value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0
                    ? value.longValue() : null;
        }
    }
}
