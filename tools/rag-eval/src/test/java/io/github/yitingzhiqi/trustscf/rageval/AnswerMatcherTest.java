package io.github.yitingzhiqi.trustscf.rageval;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class AnswerMatcherTest {

    @Test
    void numbersKeepTheirUnitAndSentenceWordsAreDropped() {
        assertThat(AnswerMatcher.matchersFor("合同签订后 5 日内")).containsExactly("5日");
        assertThat(AnswerMatcher.matchersFor("2℃ 至 7℃")).containsExactly("2℃", "7℃");
        assertThat(AnswerMatcher.matchersFor("-1℃ 至 2℃")).containsExactly("-1℃", "2℃");
        assertThat(AnswerMatcher.matchersFor("每日按合同总价的 4.4% 计")).containsExactly("4.4%");
        assertThat(AnswerMatcher.matchersFor("64.00 元/托盘/天")).containsExactly("64.00元/托盘/天");
        assertThat(AnswerMatcher.matchersFor("3 个工作日")).containsExactly("3个工作日");
    }

    @Test
    void datesAndTextValuesMustAppearWhole() {
        assertThat(AnswerMatcher.matchersFor("2027-01-10")).containsExactly("2027-01-10");
        assertThat(AnswerMatcher.matchersFor("无追索权")).containsExactly("无追索权");
    }

    @Test
    void normalisesSpacingCommasChineseDatesAndFullWidthCharacters() {
        assertThat(AnswerMatcher.matches("合同于2027年1月10日签订[1]", List.of("2027-01-10"))).isTrue();
        assertThat(AnswerMatcher.matches("总价为 6,063,200 元", List.of("6063200元"))).isTrue();
        assertThat(AnswerMatcher.matches("比例为７７％", List.of("77%"))).isTrue();
        assertThat(AnswerMatcher.matches("温度 2 ℃ 至 7 ℃", List.of("2℃", "7℃"))).isTrue();
        assertThat(AnswerMatcher.matches("到期前提前10天提醒", AnswerMatcher.matchersFor("到期前 10 日提醒买方付款")))
                .isTrue();
        assertThat(AnswerMatcher.matches("融资期限 90 日", AnswerMatcher.matchersFor("90 天"))).isTrue();
    }

    @Test
    void aNumberIsNotFoundInsideALargerNumber() {
        assertThat(AnswerMatcher.matches("签约后15日内交货", List.of("5日"))).isFalse();
        assertThat(AnswerMatcher.matches("签约后5日内交货", List.of("5日"))).isTrue();
        assertThat(AnswerMatcher.matches("融资比例 8.64%", List.of("64%"))).isFalse();
        assertThat(AnswerMatcher.matches("付款账期 300 日", List.of("30"))).isFalse();
    }

    @Test
    void aPositiveValueIsNotFoundInANegativeOneButRangeDashesAreFine() {
        assertThat(AnswerMatcher.matches("运输温度 -2℃ 至 -7℃", AnswerMatcher.matchersFor("2℃ 至 7℃"))).isFalse();
        assertThat(AnswerMatcher.matches("运输温度 2℃ 至 -7℃", AnswerMatcher.matchersFor("2℃ 至 7℃"))).isFalse();
        assertThat(AnswerMatcher.matches("运输温度 2℃-7℃", AnswerMatcher.matchersFor("2℃ 至 7℃"))).isTrue();
        assertThat(AnswerMatcher.matches("库内 -1℃ 至 2℃", AnswerMatcher.matchersFor("-1℃ 至 2℃"))).isTrue();
        assertThat(AnswerMatcher.matches("库内 1℃ 至 2℃", AnswerMatcher.matchersFor("-1℃ 至 2℃"))).isFalse();
    }

    @Test
    void everyMatcherIsRequiredAndNothingMatchesAnEmptyListOrNoText() {
        assertThat(AnswerMatcher.matches("2℃ 至 8℃", List.of("2℃", "7℃"))).isFalse();
        assertThat(AnswerMatcher.matches("任何回答", List.of())).isFalse();
        assertThat(AnswerMatcher.matches(null, List.of("x"))).isFalse();
    }

    @Test
    void alternativesNeedOnlyOneMatchButKeepNumberBoundaries() {
        List<String> rent = List.of("2027-06-28|2027-06-27");

        assertThat(AnswerMatcher.matches("租期到 2027年6月27日 结束", rent)).isTrue();
        assertThat(AnswerMatcher.matches("租期到 2027年7月27日 结束", rent)).isFalse();
        assertThat(AnswerMatcher.matches("需要 13 人审批", List.of("3人|三人"))).isFalse();
    }
}
