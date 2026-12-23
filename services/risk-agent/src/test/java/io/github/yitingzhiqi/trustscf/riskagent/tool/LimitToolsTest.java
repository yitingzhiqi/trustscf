package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.tool.LimitTools.LimitCheck;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LimitToolsTest {

    private final LimitTools tools = new LimitTools();

    @ParameterizedTest
    @CsvSource({"2,3,BELOW,false", "3,3,EQUAL,false", "3.0,3,EQUAL,false", "4,3,ABOVE,true", "3.01,3,ABOVE,true"})
    void onlyMoreThanTheLimitExceedsIt(String value, String limit, String relation, boolean exceeds) {
        LimitCheck check = tools.compareWithLimit(value, limit, null);

        assertThat(check.relation()).isEqualTo(relation);
        assertThat(check.exceeds()).isEqualTo(exceeds);
        assertThat(check.percent()).isNull();
        assertThat(check.conclusion()).contains(exceeds ? "，超过" : "没有超过");
    }

    @ParameterizedTest
    @CsvSource({"69200,86500,EQUAL,80", "69200.01,86500,ABOVE,80", "69199.99,86500,BELOW,80", "85000,100000,ABOVE,85"})
    void sharesCompareExactlyEvenWhenThePercentageShownIsRounded(String value, String base, String relation,
            String percent) {
        LimitCheck check = tools.compareWithLimit(value, "80", base);

        assertThat(check.relation()).isEqualTo(relation);
        assertThat(check.percent()).isEqualByComparingTo(new BigDecimal(percent));
    }

    @Test
    void acceptsThousandsSeparatorsAndAPercentSign() {
        assertThat(tools.compareWithLimit("80,000.00", "80%", "100,000").relation()).isEqualTo("EQUAL");
    }

    @Test
    void tellsTheModelWhatIsWrongWithItsNumbers() {
        for (String bad : new String[] {null, "", "三", "3 条", "1e9", "0.123456789"}) {
            assertThatThrownBy(() -> tools.compareWithLimit(bad, "3", null)).isInstanceOf(AgentToolException.class)
                    .hasMessage("value must be a plain decimal number");
        }
        assertThatThrownBy(() -> tools.compareWithLimit("3", "80", "0")).isInstanceOf(AgentToolException.class)
                .hasMessage("percentOf must be greater than 0");
    }
}
