package io.github.yitingzhiqi.trustscf.knowledge.index;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.knowledge.document.AnchorStatus;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Notices a change of the index rules that nobody declared (R12, ADR-0041): everything written for a fixed document
 * under fixed settings is hashed and compared with the hash recorded for the current {@link IndexRules#VERSION}.
 */
class IndexRulesTest {

    /** Hash of what version {@link IndexRules#VERSION} writes. Change both together, never this one alone. */
    private static final int RECORDED_VERSION = 1;
    private static final String RECORDED_HASH = "119dc026f1d7c73591bf4d3268c9af0fe2fd36ea89b51aa84e892e8a870cc208";

    private static final String TEXT = """
            # 冷链水果采购合同

            > 合成数据，仅用于 TrustSCF 演示。

            买方：甲果业有限公司

            ## 第一条 标的

            - 货物：海南金煌芒
            - 数量：120 吨

            ## 第二条 冷链要求

            运输途中厢内温度应保持在 2 至 8 摄氏度。每五分钟记录一次，记录随货同行。超温累计三十分钟以上的，买方有权拒收！\
            承运方应当在一小时内通知买卖双方；未通知的，按合同总价的百分之五支付违约金。

            ```
            # 不是标题
            ```

            ### 2.1 验收

            到货后 24 小时内完成验收。

            ## 第三条 争议解决

            合同签订地人民法院管辖。
            """;

    @Test
    void aChangeOfWhatIsIndexedNeedsANewRulesVersion() {
        var version = new DocumentVersion(1, "contract-1", 1, DocumentType.CONTRACT, "冷链水果采购合同", "text/markdown",
                TEXT.length(), "hash", "key", "anchor", AnchorStatus.SUBMITTED, 1, Instant.EPOCH, null, 1L,
                Instant.EPOCH, Instant.EPOCH);
        MarkdownChunker chunker = new IndexSpec(IndexRules.VERSION, 1024, 100, 20, 60, "qwen/text-embedding-v4", null).chunker();
        DocumentLead lead = chunker.lead(TEXT, version.title());
        List<Chunk> chunks = chunker.chunk("contract-1", 1, TEXT);
        assertThat(chunks).hasSizeGreaterThan(5);

        var json = JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
        StringBuilder written = new StringBuilder(lead.text());
        for (Chunk c : chunks) {
            written.append('\n').append(c.chunkId()).append('|').append(c.startOffset()).append('-')
                    .append(c.endOffset()).append('|').append(c.section()).append('|')
                    .append(IndexDispatcher.embeddingInput(version, c, lead));
        }
        written.append('\n').append(json.writeValueAsString(ElasticsearchChunkStore.createRequest()));
        written.append('\n').append(json.writeValueAsString(
                new MilvusChunkStore(null, "collection", 1024).createRequest()));

        assertThat(new Recorded(IndexRules.VERSION,
                Digest.sha256(written.toString().getBytes(StandardCharsets.UTF_8)).toHex()))
                .as("What is indexed for the same original changed. Raise IndexRules.VERSION, record the new version "
                        + "and hash here, and rebuild running indexes with `make index-rebuild` (ADR-0041)")
                .isEqualTo(new Recorded(RECORDED_VERSION, RECORDED_HASH));
    }

    private record Recorded(int version, String hash) {
    }
}
