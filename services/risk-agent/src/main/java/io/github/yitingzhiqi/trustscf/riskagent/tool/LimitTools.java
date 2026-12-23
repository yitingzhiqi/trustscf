package io.github.yitingzhiqi.trustscf.riskagent.tool;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Pattern;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * Compares a number with a limit in code (T612, ADR-0036). A model reads the two numbers well but compares them
 * badly: it took 3 readings for "more than 3" ten times out of ten (T611, R-11).
 *
 * <p>The numbers are whatever the model passes in, so a result proves the comparison, not the numbers. The advice
 * parser therefore accepts it as evidence only when each number was returned by another tool of the same run.
 */
@Component
public class LimitTools implements RiskTool {

    public static final String NAME = "compareWithLimit";

    private static final Pattern NUMBER = Pattern.compile("-?[0-9]{1,18}(\\.[0-9]{1,8})?");
    private static final BigDecimal HUNDRED = new BigDecimal(100);

    /**
     * @param percentOf the base {@code value} is a share of; {@code null} when the two numbers compare directly
     * @param percent   {@code value} as a percentage of {@code percentOf}, for reading only (4 decimals); the
     *                  comparison itself is exact
     * @param relation  ABOVE, EQUAL or BELOW the limit
     * @param exceeds   true only for ABOVE
     */
    public record LimitCheck(BigDecimal value, BigDecimal limit, BigDecimal percentOf, BigDecimal percent,
            String relation, boolean exceeds, String conclusion) {
    }

    @Tool(name = NAME, description = "比较一个数是否超过上限，由程序精确计算。拿查到的数字和制度写明的上限或阈值比较时"
            + "用它，不要自己比较。relation 为 ABOVE 高于、EQUAL 刚好等于、BELOW 低于；"
            + "exceeds=true 才是“超过”，刚好等于不算超过。制度写的是“达到”时，EQUAL 也算达到。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public LimitCheck compareWithLimit(
            @ToolParam(description = "实际值，只写数字，原样取自其他工具的结果，例如融资金额、超温读数条数")
            String value,
            @ToolParam(description = "制度原文写明的上限，去掉百分号和单位只写数字") String limit,
            @ToolParam(required = false, description = "上限是百分比时必填：计算比例的基数，例如应收金额；"
                    + "直接比较两个数时留空") String percentOf) {
        BigDecimal actual = number("value", value);
        BigDecimal max = number("limit", limit);
        BigDecimal base = percentOf == null || percentOf.isBlank() ? null : number("percentOf", percentOf);
        if (base != null && base.signum() <= 0) {
            throw new AgentToolException("percentOf must be greater than 0");
        }
        // value / base * 100 against max, without dividing: 69200 of 86500 is exactly 80%.
        int order = base == null ? actual.compareTo(max) : actual.multiply(HUNDRED).compareTo(max.multiply(base));
        BigDecimal percent = base == null ? null
                : plain(actual.multiply(HUNDRED).divide(base, 4, RoundingMode.HALF_UP));
        String shown = base == null ? actual.toPlainString()
                : actual.toPlainString() + " 占 " + base.toPlainString() + " 的 " + percent.toPlainString() + "%，";
        String bound = max.toPlainString() + (base == null ? "" : "%");
        String relation = order > 0 ? "ABOVE" : order == 0 ? "EQUAL" : "BELOW";
        String conclusion = shown + switch (relation) {
            case "ABOVE" -> "高于上限 " + bound + "，超过";
            case "EQUAL" -> "刚好等于上限 " + bound + "，没有超过。制度写“超过 " + bound
                    + "”才适用的要求不触发，写“达到 " + bound + "”就适用的要求触发";
            default -> "低于上限 " + bound + "，没有超过";
        };
        return new LimitCheck(actual, max, base, percent, relation, order > 0, conclusion);
    }

    private static BigDecimal number(String name, String text) {
        String digits = text == null ? "" : text.strip().replaceAll("[,，]", "").replaceAll("\\s*[%％]$", "");
        if (!NUMBER.matcher(digits).matches()) {
            throw new AgentToolException(name + " must be a plain decimal number");
        }
        return plain(new BigDecimal(digits));
    }

    private static BigDecimal plain(BigDecimal n) {
        BigDecimal stripped = n.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }
}
