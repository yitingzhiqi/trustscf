package io.github.yitingzhiqi.trustscf.riskagent.review;

import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Evidence;
import io.github.yitingzhiqi.trustscf.riskagent.review.RiskAdvice.Recommendation;
import io.github.yitingzhiqi.trustscf.riskagent.tool.LimitTools;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * Rules that need no judgement, decided from the run's own tool results instead of by the model (T612, ADR-0036).
 *
 * <ul>
 *   <li>REJECT: the financing is larger than the receivable, or the receivable is overdue.</li>
 *   <li>Not APPROVE: the batch has excursion readings and the run never showed that they stay within a limit a
 *       policy gives. The model once approved a batch with 26 of them after asking the policies only about the
 *       financing ratio. The limit itself is policy text the model has to read, so it passes it to
 *       {@link LimitTools}; here only that comparison is checked.</li>
 * </ul>
 */
final class HardLimits {

    /**
     * @param outcome  the advice this rule demands: REJECT, or MANUAL_REVIEW instead of an approval
     * @param reason   the broken rule, in Chinese
     * @param evidence the facts that show it
     */
    record Breach(Recommendation outcome, String reason, List<Evidence> evidence) {
    }

    private HardLimits() {
    }

    /** Only results about this receivable and financing count; the model may have looked at others. */
    static List<Breach> breaches(List<ToolStep> steps, String receivableId, String financingId) {
        BigDecimal financed = null;
        BigDecimal owed = null;
        boolean overdue = false;
        for (ToolStep step : steps) {
            if (step.failed()) {
                continue;
            }
            JsonNode result = ToolResults.data(step.result());
            switch (step.tool()) {
                case "getFinancing" -> {
                    if (financingId.equals(result.path("id").asString(""))
                            && receivableId.equals(result.path("receivableId").asString(""))) {
                        financed = ToolResults.decimal(result.path("amount"));
                    }
                }
                case "getReceivable" -> {
                    if (receivableId.equals(result.path("id").asString(""))) {
                        owed = ToolResults.decimal(result.path("amount"));
                    }
                }
                case "getLatestReconciliation" -> {
                    // paymentDue describes the receivable the call was made for.
                    if (receivableId.equals(ToolResults.data(step.arguments()).path("receivableId").asString("").trim())) {
                        for (JsonNode d : result.path("discrepancies")) {
                            overdue |= "OVERDUE".equals(d.path("paymentDue").asString(""));
                        }
                    }
                }
                default -> {
                    // no hard limit rests on this tool
                }
            }
        }
        List<Breach> breaches = new ArrayList<>();
        if (financed != null && owed != null && financed.compareTo(owed) > 0) {
            breaches.add(new Breach(Recommendation.REJECT, "融资金额 " + financed.toPlainString() + " 超过应收金额 " + owed.toPlainString(),
                    List.of(new Evidence("getFinancing", "amount", financed.toPlainString(), true),
                            new Evidence("getReceivable", "amount", owed.toPlainString(), true))));
        }
        if (overdue) {
            breaches.add(new Breach(Recommendation.REJECT, "应收已逾期且未付款",
                    List.of(new Evidence("getLatestReconciliation", "paymentDue", "OVERDUE", true))));
        }
        String ownBatch = batchOf(steps, receivableId);
        for (ToolStep step : steps) {
            if (step.failed() || !step.tool().equals("getBatchTemperature")) {
                continue;
            }
            JsonNode batch = ToolResults.data(step.result());
            if (ownBatch != null && !ownBatch.equals(batch.path("batchNo").asString(""))) {
                continue;
            }
            BigDecimal readings = ToolResults.decimal(batch.path("excursionReadings"));
            if (readings != null && readings.signum() > 0 && !withinPolicyLimit(steps, batch, readings)) {
                breaches.add(new Breach(Recommendation.MANUAL_REVIEW, "批次 " + batch.path("batchNo").asString("")
                        + " 有 " + readings.toPlainString() + " 条超温读数，没有核对出它们在制度允许的范围内",
                        List.of(new Evidence("getBatchTemperature", "excursionReadings", readings.toPlainString(),
                                true))));
            }
        }
        return breaches;
    }

    /**
     * The batch behind the receivable, following its order in the results; {@code null} when the run did not look it
     * up. Then every batch it read counts, because the financing's own may be among them.
     */
    private static String batchOf(List<ToolStep> steps, String receivableId) {
        String orderId = field(steps, "getReceivable", receivableId, "orderId");
        return orderId == null ? null : field(steps, "getOrder", orderId, "batchNo");
    }

    private static String field(List<ToolStep> steps, String tool, String id, String field) {
        return steps.stream().filter(step -> !step.failed() && step.tool().equals(tool))
                .map(step -> ToolResults.data(step.result()))
                .filter(result -> id.equals(result.path("id").asString("")))
                .map(result -> result.path(field).asString("")).filter(value -> !value.isBlank())
                .findFirst().orElse(null);
    }

    /**
     * Whether a comparison of this run found the batch's excursions within a number some policy answer holds. Policies
     * count either per window or per batch, so the value may be the worst window's readings or the batch total.
     */
    private static boolean withinPolicyLimit(List<ToolStep> steps, JsonNode batch, BigDecimal total) {
        if (batch.path("truncated").asBoolean(false)) {
            return false; // later windows were not read and may be worse
        }
        BigDecimal worst = ToolResults.decimal(batch.path("maxExcursionReadingsPerWindow"));
        boolean within = false;
        for (ToolStep step : steps) {
            if (step.failed() || !step.tool().equals(LimitTools.NAME)) {
                continue;
            }
            JsonNode check = ToolResults.data(step.result());
            BigDecimal value = ToolResults.decimal(check.path("value"));
            BigDecimal limit = ToolResults.decimal(check.path("limit"));
            boolean aboutExcursions = value != null && (value.compareTo(total) == 0
                    || worst != null && value.compareTo(worst) == 0);
            if (!aboutExcursions || limit == null || check.path("percentOf").isNumber()) {
                continue;
            }
            if (check.path("exceeds").asBoolean(true)) {
                return false;
            }
            within |= steps.stream().anyMatch(s -> !s.failed() && s.tool().equals("askPolicy")
                    && AdviceParser.reports(s, limit));
        }
        return within;
    }
}
