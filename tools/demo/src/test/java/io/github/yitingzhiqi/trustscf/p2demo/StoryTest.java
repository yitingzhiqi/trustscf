package io.github.yitingzhiqi.trustscf.p2demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class StoryTest {

    @Test
    void asksAboutTheRevisedContractByItsNameWithoutTheRevisionMark() {
        Story s = Fixtures.story();

        assertThat(s.purchase().key()).isEqualTo("contract-purchase-0001:v2");
        assertThat(s.price().text()).isEqualTo("《冷链水果采购合同（芒果，第 1 号）》现在的单价是多少？");
        assertThat(s.price().mustSay()).containsExactly("75790");
        assertThat(s.price().mustCite()).containsExactly("contract-purchase-0001:v2");
    }

    @Test
    void conflictNeedsBothSourcesAndBothFigures() {
        Story s = Fixtures.story();

        assertThat(s.conflict().mustCite()).containsExactly("contract-purchase-0001:v2", "policy-cold-chain-0001:v1");
        assertThat(s.conflict().mustSay()).containsExactly("15", "20");
        assertThat(s.conflict().text()).contains("《冷链温控与异常处置规定（2026 版）》");
    }

    @Test
    void refusalExpectsNoAnswer() {
        Story.Question q = Fixtures.story().refusal();

        assertThat(q.answered()).isFalse();
        assertThat(q.mustCite()).isEmpty();
    }

    @Test
    void latestKeepsOneVersionPerDocumentAndPreviousFindsTheOneBefore() {
        Story s = Fixtures.story();

        assertThat(s.latest()).extracting(Story.Doc::key)
                .containsExactly("contract-purchase-0001:v2", "contract-purchase-0002:v1", "policy-cold-chain-0001:v1");
        assertThat(s.previous(s.purchase())).map(Story.Doc::key).contains("contract-purchase-0001:v1");
        assertThat(s.previous(s.policy())).isEmpty();
    }

    @Test
    void figuresAreTheLeadingNumber() {
        assertThat(Story.number("75790 元/吨")).isEqualTo("75790");
        assertThat(Story.number("8.64%")).isEqualTo("8.64");
        assertThatThrownBy(() -> Story.number("验收合格后 30 日")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void manifestWithoutRevisionOrPolicyIsRejectedWithAHint() {
        assertThatThrownBy(() -> Story.from(Fixtures.json("{\"documents\":[]}")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--revise");
        assertThatThrownBy(() -> Story.from(Fixtures.json("""
                {"documents":[{"docId":"contract-purchase-0001","version":2,"title":"t","facts":[]}]}""")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("--policies");
    }

    @Test
    void missingFactIsReportedByName() {
        assertThatThrownBy(() -> Story.from(Fixtures.json("""
                {"documents":[{"docId":"contract-purchase-0001","version":2,"title":"t","facts":[]},
                              {"docId":"policy-cold-chain-0001","version":1,"title":"p","facts":[]}]}""")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unit_price");
    }
}
