package io.github.yitingzhiqi.trustscf.knowledge.index;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class MarkdownChunkerTest {

    private final MarkdownChunker chunker = new MarkdownChunker(100, 20);

    private static final String CONTRACT = """
            # 冷链水果采购合同

            > 合成数据，仅用于 TrustSCF 演示。

            ## 第一条 标的

            - 货物：海南金煌芒
            - 数量：120 吨

            ## 第二条 付款

            - 单价：8600 元/吨
            - 付款期限：验收后 30 日内

            ### 逾期

            逾期付款按日万分之五支付违约金。
            """;

    @Test
    void chunksFollowTheHeadingsAndCarryTheirPath() {
        List<Chunk> chunks = chunker.chunk("contract-1", 2, CONTRACT);

        assertThat(chunks).extracting(Chunk::sectionPath).containsExactly(
                List.of("冷链水果采购合同"),
                List.of("冷链水果采购合同", "第一条 标的"),
                List.of("冷链水果采购合同", "第二条 付款"),
                List.of("冷链水果采购合同", "第二条 付款", "逾期"));
        assertThat(chunks.get(1).text()).isEqualTo("- 货物：海南金煌芒\n- 数量：120 吨");
        assertThat(chunks.get(3).section()).isEqualTo("冷链水果采购合同 / 第二条 付款 / 逾期");
        assertThat(chunks).extracting(Chunk::seq).containsExactly(0, 1, 2, 3);
        assertThat(chunks).extracting(Chunk::chunkId)
                .containsExactly("contract-1:v2:0", "contract-1:v2:1", "contract-1:v2:2", "contract-1:v2:3");
    }

    @Test
    void sectionPathRecomputesEveryChunksHeadingsWhateverTheSizeSettings() {
        for (MarkdownChunker c : List.of(chunker, new MarkdownChunker(50, 0), new MarkdownChunker(500, 80))) {
            for (Chunk chunk : c.chunk("d", 1, CONTRACT)) {
                assertThat(MarkdownChunker.sectionPath(CONTRACT, chunk.startOffset(), chunk.endOffset()))
                        .contains(chunk.sectionPath());
            }
        }
    }

    @Test
    void sectionPathIsEmptyForRangesAcrossOrOutsideSections() {
        int heading = CONTRACT.indexOf("## 第二条");
        assertThat(MarkdownChunker.sectionPath(CONTRACT, heading - 5, heading + 5)).isEmpty();
        assertThat(MarkdownChunker.sectionPath(CONTRACT, 0, CONTRACT.length())).isEmpty();
        assertThat(MarkdownChunker.sectionPath(CONTRACT, heading, heading + 3)).as("the heading line itself")
                .isEmpty();
    }

    @Test
    void offsetsPointBackIntoTheOriginal() {
        for (Chunk c : chunker.chunk("contract-1", 1, CONTRACT)) {
            assertThat(CONTRACT.substring(c.startOffset(), c.endOffset())).isEqualTo(c.text());
        }
    }

    @Test
    void aSiblingHeadingClosesTheDeeperOnes() {
        String text = "# A\n## B\n### C\nc\n## D\nd\n";
        assertThat(chunker.chunk("d", 1, text)).extracting(Chunk::sectionPath)
                .containsExactly(List.of("A", "B", "C"), List.of("A", "D"));
    }

    @Test
    void textBeforeTheFirstHeadingHasAnEmptyPathAndPlainTextIsOneSection() {
        assertThat(chunker.chunk("d", 1, "前言\n# 标题\n正文")).extracting(Chunk::sectionPath)
                .containsExactly(List.of(), List.of("标题"));
        assertThat(chunker.chunk("d", 1, "只有一段纯文本。")).singleElement()
                .satisfies(c -> assertThat(c.sectionPath()).isEmpty());
    }

    @Test
    void headingsInsideFencedCodeAreText() {
        String text = "# 标题\n```\n# not a heading\n```\n";
        assertThat(chunker.chunk("d", 1, text)).singleElement().satisfies(c -> {
            assertThat(c.sectionPath()).containsExactly("标题");
            assertThat(c.text()).contains("# not a heading");
        });
    }

    @Test
    void aFenceClosesOnlyWithTheSameMarkerAtLeastAsLong() {
        String text = """
                # 说明

                ````markdown
                ```
                ## Example only
                ```
                ````

                ## 付款

                - 付款期限：验收后 30 日内

                ~~~
                ```
                ## 仍在代码块里
                ~~~ not a closing fence
                ~~~

                ## 交付
                """;
        List<Chunk> chunks = chunker.chunk("d", 1, text);
        assertThat(chunks).extracting(Chunk::sectionPath)
                .containsExactly(List.of("说明"), List.of("说明", "付款"));
        assertThat(chunks.get(1).text()).contains("付款期限").contains("## 仍在代码块里");
        assertThat(chunks.get(0).text()).contains("## Example only");
    }

    @Test
    void anUnclosedFenceRunsToTheEnd() {
        assertThat(chunker.chunk("d", 1, "# 标题\n```\n## 不是标题\n")).singleElement()
                .satisfies(c -> assertThat(c.sectionPath()).containsExactly("标题"));
    }

    @Test
    void hardCutsKeepTheOverlapAtEveryBoundary() {
        // 1,200 characters without a sentence end or whitespace, default settings.
        String text = "甲乙丙丁戊己庚辛壬癸".repeat(120);
        List<Chunk> chunks = new MarkdownChunker(500, 80).chunk("d", 1, text);

        assertThat(chunks).hasSizeGreaterThan(2);
        assertThat(chunks).allSatisfy(c -> assertThat(c.text().length()).isLessThanOrEqualTo(500));
        for (int i = 1; i < chunks.size(); i++) {
            assertThat(chunks.get(i - 1).endOffset() - chunks.get(i).startOffset()).as("overlap at boundary " + i)
                    .isEqualTo(80);
        }
        assertThat(chunks.getFirst().startOffset()).isZero();
        assertThat(chunks.getLast().endOffset()).isEqualTo(text.length());
    }

    @Test
    void longSentencesAlsoOverlapAtTheirBoundaries() {
        String sentence = "本条所称冷链运输是指在运输全过程中使货物始终处于规定温度范围内的运输方式".repeat(5) + "。";
        String text = "# 定义\n\n" + sentence.repeat(4);
        List<Chunk> chunks = new MarkdownChunker(500, 80).chunk("d", 1, text);

        assertThat(chunks).hasSizeGreaterThan(1);
        for (int i = 1; i < chunks.size(); i++) {
            assertThat(chunks.get(i).startOffset()).isLessThan(chunks.get(i - 1).endOffset());
        }
    }

    @Test
    void emptyAndHeadingOnlyDocumentsHaveNoChunks() {
        assertThat(chunker.chunk("d", 1, "")).isEmpty();
        assertThat(chunker.chunk("d", 1, "# 标题\n\n## 小节\n   \n")).isEmpty();
    }

    @Test
    void aLongSectionIsSplitAtSentenceEndsWithOverlapAndLosesNothing() {
        StringBuilder body = new StringBuilder("# 制度\n\n");
        for (int i = 1; i <= 30; i++) {
            body.append("第").append(i).append("项规定的内容在这里说明。");
        }
        String text = body.toString();
        List<Chunk> chunks = chunker.chunk("policy-1", 1, text);

        assertThat(chunks).hasSizeGreaterThan(3);
        assertThat(chunks).allSatisfy(c -> assertThat(c.text().length()).isLessThanOrEqualTo(100));
        for (int i = 1; i < chunks.size(); i++) {
            Chunk prev = chunks.get(i - 1);
            Chunk next = chunks.get(i);
            assertThat(next.startOffset()).as("overlap").isLessThan(prev.endOffset());
            assertThat(prev.endOffset() - next.startOffset()).isLessThanOrEqualTo(20);
            assertThat(prev.text()).endsWith("。");
        }
        for (int i = 1; i <= 30; i++) {
            String sentence = "第" + i + "项规定的内容在这里说明。";
            assertThat(chunks).as(sentence).anySatisfy(c -> assertThat(c.text()).contains(sentence));
        }
        assertThat(chunks.getFirst().startOffset()).isEqualTo(text.indexOf("第1项"));
        assertThat(chunks.getLast().endOffset()).isEqualTo(text.length());
    }

    @Test
    void paragraphsArePackedTogetherUpToTheLimit() {
        String text = "甲".repeat(40) + "\n\n" + "乙".repeat(40) + "\n\n" + "丙".repeat(40);
        List<Chunk> chunks = new MarkdownChunker(100, 0).chunk("d", 1, text);
        assertThat(chunks).extracting(Chunk::text)
                .containsExactly("甲".repeat(40) + "\n\n" + "乙".repeat(40), "丙".repeat(40));
    }

    @Test
    void aSentenceLongerThanTheLimitIsCutWithoutSplittingASurrogatePair() {
        // U+20000 is outside the BMP: two UTF-16 chars that must stay together.
        String rare = new String(Character.toChars(0x20000));
        String text = "字".repeat(99) + rare + "字".repeat(150);
        List<Chunk> chunks = new MarkdownChunker(100, 0).chunk("d", 1, text);

        assertThat(chunks).allSatisfy(c -> {
            assertThat(c.text().length()).isLessThanOrEqualTo(100);
            assertThat(Character.isLowSurrogate(c.text().charAt(0))).isFalse();
            assertThat(Character.isHighSurrogate(c.text().charAt(c.text().length() - 1))).isFalse();
        });
        assertThat(String.join("", chunks.stream().map(Chunk::text).toList())).isEqualTo(text);
    }

    @Test
    void sameInputSameChunks() {
        assertThat(chunker.chunk("d", 1, CONTRACT)).isEqualTo(chunker.chunk("d", 1, CONTRACT));
    }

    @Test
    void windowsLineEndingsAreUnderstood() {
        assertThat(chunker.chunk("d", 1, "# 标题\r\n\r\n正文\r\n")).singleElement().satisfies(c -> {
            assertThat(c.sectionPath()).containsExactly("标题");
            assertThat(c.text()).isEqualTo("正文");
        });
    }

    @Test
    void rejectsSettingsThatCannotWork() {
        assertThatThrownBy(() -> new MarkdownChunker(10, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MarkdownChunker(100, 60)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MarkdownChunker(100, -1)).isInstanceOf(IllegalArgumentException.class);
    }
}
