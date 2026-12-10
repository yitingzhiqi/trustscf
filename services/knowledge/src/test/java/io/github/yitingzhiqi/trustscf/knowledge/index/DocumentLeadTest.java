package io.github.yitingzhiqi.trustscf.knowledge.index;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class DocumentLeadTest {

    private static final String CONTRACT = """
            # 保理合同（第 1 号）

            > 合成数据，仅用于 TrustSCF 演示。

            合同编号：FC-2026-0001

            - 签订日期：2026-11-02

            ## 第一条 合同各方

            - 保理商：甲商业保理有限公司
            - 卖方（债权人）：乙农产品有限公司

            ## 第二条 转让的应收账款

            - 应收账款金额：1200000 元
            """;

    @Test
    void takesTheOpeningLinesWithoutMarkdownMarkersAndWithoutTheTitleHeading() {
        DocumentLead lead = DocumentLead.of(CONTRACT, "保理合同（第 1 号）", 200);
        assertThat(lead.text()).isEqualTo("合成数据，仅用于 TrustSCF 演示。 合同编号：FC-2026-0001 签订日期：2026-11-02 "
                + "第一条 合同各方 保理商：甲商业保理有限公司 卖方（债权人）：乙农产品有限公司 第二条 转让的应收账款 应收账款金额：1200000 元");
        assertThat(CONTRACT.substring(lead.startOffset(), lead.endOffset())).startsWith("合成数据").endsWith("1200000 元");
    }

    @Test
    void stopsAtTheLimitAndRecordsWhereInTheOriginalItEnds() {
        DocumentLead lead = DocumentLead.of(CONTRACT, "保理合同（第 1 号）", 30);
        assertThat(lead.text()).hasSize(30).startsWith("合成数据").endsWith("合同编号：FC-");
        assertThat(CONTRACT.substring(lead.startOffset(), lead.endOffset())).endsWith("合同编号：FC-");
    }

    @Test
    void stopsWhenOnlyTheSeparatorWouldFit() {
        assertThat(DocumentLead.of("a".repeat(199) + "\nb", null, 200).text()).isEqualTo("a".repeat(199));
        assertThat(DocumentLead.of("a".repeat(198) + "\nbc", null, 200).text()).isEqualTo("a".repeat(198) + " b");
    }

    @Test
    void keepsAHeadingThatIsNotTheTitle() {
        DocumentLead lead = DocumentLead.of("# 另一个标题\n\n正文", "保理合同", 200);
        assertThat(lead.text()).isEqualTo("另一个标题 正文");
    }

    @Test
    void stopsAtAFencedCodeBlock() {
        DocumentLead lead = DocumentLead.of("说明一行\n```\nignore\n```\n后文", null, 200);
        assertThat(lead.text()).isEqualTo("说明一行");
    }

    @Test
    void isEmptyForAnEmptyDocumentATitleOnlyDocumentOrAZeroLimit() {
        assertThat(DocumentLead.of("", "t", 200).isEmpty()).isTrue();
        assertThat(DocumentLead.of("# t\n\n", "t", 200).isEmpty()).isTrue();
        assertThat(DocumentLead.of(CONTRACT, "t", 0).isEmpty()).isTrue();
    }

    @Test
    void neverEndsInTheMiddleOfASurrogatePair() {
        DocumentLead lead = DocumentLead.of("ab🍎cd", null, 3);
        assertThat(lead.text()).isEqualTo("ab");
    }

    @Test
    void aChunkCoversTheLeadOnlyWhenItHoldsAllOfIt() {
        var lead = new DocumentLead("x", 10, 40);
        assertThat(lead.coveredBy(new Chunk("d", 1, 0, List.of(), "y".repeat(50), 0, 50))).isTrue();
        assertThat(lead.coveredBy(new Chunk("d", 1, 0, List.of(), "y".repeat(30), 0, 30))).isFalse();
        assertThat(lead.coveredBy(new Chunk("d", 1, 1, List.of(), "y".repeat(30), 20, 50))).isFalse();
    }
}
