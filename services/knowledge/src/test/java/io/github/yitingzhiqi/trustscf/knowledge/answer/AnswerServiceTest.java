package io.github.yitingzhiqi.trustscf.knowledge.answer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingResult;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.RerankRequest;
import io.github.yitingzhiqi.trustscf.common.ai.RerankResult;
import io.github.yitingzhiqi.trustscf.common.ai.TokenUsage;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.anchor.DocumentVerifier;
import io.github.yitingzhiqi.trustscf.knowledge.anchor.LedgerClient;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult.RefusalReason;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult.Verification;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult.WarningType;
import io.github.yitingzhiqi.trustscf.knowledge.document.AnchorStatus;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.knowledge.document.InMemoryObjectStore;
import io.github.yitingzhiqi.trustscf.knowledge.index.Chunk;
import io.github.yitingzhiqi.trustscf.knowledge.index.MarkdownChunker;
import io.github.yitingzhiqi.trustscf.knowledge.search.HybridSearchService;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchFilter;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchHit;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchProperties;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult.Degradation;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AnswerServiceTest {

    private static final String CONTRACT = """
            # 采购合同

            ## 第二条 价格与付款

            单价：8600 元/吨。付款期限：验收合格后 30 日内。

            ## 第三条 冷链要求

            厢内温度保持在 2 至 8 摄氏度。
            """;
    private static final String POLICY = """
            # 融资审批制度

            单笔融资超过 500 万元须经风险管理委员会审批。
            """;

    private final InMemoryObjectStore store = new InMemoryObjectStore();
    private final LedgerClient ledger = mock(LedgerClient.class);
    private final Map<String, Digest> chain = new HashMap<>();
    private final DocumentRepository documents = mock(DocumentRepository.class);
    private final HybridSearchService search = mock(HybridSearchService.class);
    private final ScriptedModel model = new ScriptedModel();
    private AnswerService service;

    @BeforeEach
    void setUp() {
        when(search.properties()).thenReturn(new SearchProperties(30, 60, 5, 20, 500, Duration.ofSeconds(5),
                new SearchProperties.Rerank(true, 20, 0), Duration.ofSeconds(3)));
        when(ledger.verify(any(), any())).thenAnswer(inv -> {
            Digest given = inv.getArgument(1);
            String key = inv.getArgument(0).toString();
            return VerifyResult.compare(given, Optional.ofNullable(chain.get(key)));
        });
        service = new AnswerService(search, documents, new DocumentVerifier(store, ledger), model,
                new AnswerProperties(8, 0.3, 800, 0));
        register("contract-1", 1, CONTRACT, true);
        register("policy-1", 1, POLICY, true);
    }

    private void register(String docId, int version, String content, boolean anchored) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        Digest hash = Digest.sha256(bytes);
        DocumentVersion v = new DocumentVersion(version, docId, version, DocumentType.CONTRACT, docId, "text/markdown",
                bytes.length, hash.toHex(), "documents/" + docId + "/" + hash.toHex(), "DOC:" + docId + ":v" + version,
                AnchorStatus.SUBMITTED, 1, Instant.EPOCH, null, 1L, Instant.EPOCH, Instant.EPOCH);
        store.replace(v.objectKey(), bytes);
        when(documents.findVersion(docId, version)).thenReturn(Optional.of(v));
        if (anchored) {
            chain.put("DOC:" + docId + ":v" + version, hash);
        }
    }

    private static SearchHit hit(int rank, String docId, String content, String text, Double score) {
        int start = content.indexOf(text);
        String hash = Digest.sha256(content.getBytes(StandardCharsets.UTF_8)).toHex();
        String section = Chunk.section(MarkdownChunker.sectionPath(content, start, start + text.length()).orElseThrow());
        return new SearchHit(rank, docId + ":v1:" + rank, docId, 1, rank, "CONTRACT", docId, section, text,
                start, start + text.length(), hash, 0.03, score, null, 1, 1);
    }

    private static final SearchHit PAY = hit(1, "contract-1", CONTRACT, "单价：8600 元/吨。付款期限：验收合格后 30 日内。", 0.9);
    private static final SearchHit TEMP = hit(2, "contract-1", CONTRACT, "厢内温度保持在 2 至 8 摄氏度。", 0.6);
    private static final SearchHit LIMIT = hit(3, "policy-1", POLICY, "单笔融资超过 500 万元须经风险管理委员会审批。", 0.5);

    private void found(boolean reranked, SearchHit... hits) {
        when(search.search(anyString(), anyInt(), any())).thenReturn(new SearchResult(List.of(hits), reranked,
                List.of(), 0));
    }

    // ---- answered -------------------------------------------------------------------------------

    @Test
    void answersFromVerifiedPassagesAndReturnsOnlyTheCitedOnes() {
        found(true, PAY, TEMP, LIMIT);
        model.reply("付款期限为验收合格后 30 日内[1]，温度 2 至 8 度[2]。");

        AnswerResult r = service.answer("  付款期限是多久？ ", SearchFilter.NONE);

        assertThat(r.answered()).isTrue();
        assertThat(r.refusalReason()).isNull();
        assertThat(r.answer()).isEqualTo("付款期限为验收合格后 30 日内[1]，温度 2 至 8 度[2]。");
        assertThat(r.citations()).extracting(AnswerResult.Citation::chunkId)
                .containsExactly(PAY.chunkId(), TEMP.chunkId());
        AnswerResult.Citation first = r.citations().getFirst();
        assertThat(first.number()).isEqualTo(1);
        assertThat(first.verification()).isEqualTo(Verification.VERIFIED);
        assertThat(CONTRACT.substring(first.startOffset(), first.endOffset())).isEqualTo(first.text());
        assertThat(first.contentHash()).isEqualTo(PAY.contentHash());
        assertThat(r.warnings()).isEmpty();
        // The prompt: system rules, every passage numbered, the stripped question; temperature and limit applied.
        ChatRequest sent = model.last;
        assertThat(sent.system()).isEqualTo(AnswerPrompt.SYSTEM);
        String user = sent.messages().getFirst().text();
        assertThat(user).contains("<资料 编号=\"1\"").contains("<资料 编号=\"3\"").contains(LIMIT.text())
                .endsWith("<问题>\n付款期限是多久？\n</问题>");
        assertThat(sent.temperature()).isZero();
        assertThat(sent.maxTokens()).isEqualTo(800);
        verify(search).search(eq("  付款期限是多久？ "), eq(8), eq(SearchFilter.NONE));
    }

    @Test
    void citationsAreRenumberedInOrderOfUse() {
        found(true, PAY, TEMP, LIMIT);
        model.reply("超过 500 万元须委员会审批[3]，付款 30 日内[1][3]。");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.answer()).isEqualTo("超过 500 万元须委员会审批[1]，付款 30 日内[2][1]。");
        assertThat(r.citations()).extracting(AnswerResult.Citation::chunkId)
                .containsExactly(LIMIT.chunkId(), PAY.chunkId());
        assertThat(r.citations()).extracting(AnswerResult.Citation::number).containsExactly(1, 2);
    }

    @Test
    void unknownCitationNumbersAreRemovedAndReported() {
        found(true, PAY);
        model.reply("付款 30 日内[1][4]。");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.answered()).isTrue();
        assertThat(r.answer()).isEqualTo("付款 30 日内[1]。");
        assertThat(r.warnings()).extracting(AnswerResult.Warning::type).containsExactly(WarningType.UNKNOWN_CITATION);
    }

    @Test
    void truncatedAnswerIsFlagged() {
        found(true, PAY);
        model.reply("付款 30 日内[1]", "length");

        assertThat(service.answer("q", SearchFilter.NONE).warnings()).extracting(AnswerResult.Warning::type)
                .containsExactly(WarningType.ANSWER_TRUNCATED);
    }

    @Test
    void withoutRerankTheScoreGateIsSkipped() {
        found(false, hit(1, "contract-1", CONTRACT, "厢内温度保持在 2 至 8 摄氏度。", null));
        model.reply("2 至 8 度[1]。");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.answered()).isTrue();
        assertThat(r.reranked()).isFalse();
    }

    @Test
    void scoresOfAStandInModelDoNotRefuseTheQuestion() {
        // The threshold was calibrated on qwen3-rerank; a chat model's 0.1 means something else (ADR-0047).
        SearchHit low = hit(1, "contract-1", CONTRACT, "厢内温度保持在 2 至 8 摄氏度。", 0.1);
        model.reply("2 至 8 度[1]。");

        found(true, low);
        assertThat(service.answer("q", SearchFilter.NONE).answered()).isFalse();

        when(search.search(anyString(), anyInt(), any())).thenReturn(new SearchResult(List.of(low), true,
                List.of(new Degradation(SearchResult.Stage.RERANK_PRIMARY, "SCORED_BY_DEEPSEEK")), 0));
        assertThat(service.answer("q", SearchFilter.NONE).answered()).isTrue();
    }

    @Test
    void searchDegradationsArePassedThrough() {
        when(search.search(anyString(), anyInt(), any())).thenReturn(new SearchResult(List.of(PAY), true,
                List.of(new Degradation(SearchResult.Stage.VECTOR, "TIMEOUT")), 0));
        model.reply("30 日内[1]。");

        assertThat(service.answer("q", SearchFilter.NONE).degraded()).extracting(Degradation::reason)
                .containsExactly("TIMEOUT");
    }

    // ---- verification policy (user decision 2026-12-10) ---------------------------------------

    @Test
    void tamperedDocumentIsLeftOutAndReported() {
        store.replace(documents.findVersion("contract-1", 1).orElseThrow().objectKey(),
                CONTRACT.replace("30 日", "90 日").getBytes(StandardCharsets.UTF_8));
        found(true, PAY, TEMP, LIMIT);
        model.reply("须委员会审批[1]。");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.answered()).isTrue();
        assertThat(r.citations()).extracting(AnswerResult.Citation::docId).containsExactly("policy-1");
        assertThat(r.warnings()).singleElement().satisfies(w -> {
            assertThat(w.type()).isEqualTo(WarningType.DOCUMENT_TAMPERED);
            assertThat(w.docId()).isEqualTo("contract-1");
            assertThat(w.version()).isEqualTo(1);
        });
        // The tampered text never reaches the model, and the verified passage is renumbered to [1].
        String user = model.last.messages().getFirst().text();
        assertThat(user).doesNotContain("30 日").doesNotContain("90 日").contains("<资料 编号=\"1\"")
                .doesNotContain("<资料 编号=\"2\"");
    }

    @Test
    void whenEveryDocumentIsTamperedTheModelIsNotAsked() {
        store.replace(documents.findVersion("contract-1", 1).orElseThrow().objectKey(),
                "forged".getBytes(StandardCharsets.UTF_8));
        found(true, PAY, TEMP);

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.answered()).isFalse();
        assertThat(r.refusalReason()).isEqualTo(RefusalReason.EVIDENCE_REJECTED);
        assertThat(r.answer()).isEqualTo(AnswerService.REFUSAL);
        assertThat(r.citations()).isEmpty();
        assertThat(r.warnings()).extracting(AnswerResult.Warning::type).containsExactly(WarningType.DOCUMENT_TAMPERED);
        assertThat(model.calls).isZero();
    }

    @Test
    void missingOriginalIsLeftOut() {
        store.delete(documents.findVersion("contract-1", 1).orElseThrow().objectKey());
        found(true, PAY);

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.refusalReason()).isEqualTo(RefusalReason.EVIDENCE_REJECTED);
        assertThat(r.warnings()).extracting(AnswerResult.Warning::type).containsExactly(WarningType.ORIGINAL_MISSING);
    }

    @Test
    void indexedPassageThatDiffersFromTheOriginalIsLeftOut() {
        SearchHit forged = new SearchHit(1, PAY.chunkId(), PAY.docId(), 1, 1, "CONTRACT", "t", "s",
                PAY.text().replace("30", "90"), PAY.startOffset(), PAY.endOffset(), PAY.contentHash(), 0.03, 0.9, null, 1, 1);
        SearchHit outOfRange = new SearchHit(1, "policy-1:v1:9", "policy-1", 1, 9, "POLICY", "t", "s", "x",
                10_000, 10_001, LIMIT.contentHash(), 0.03, 0.8, null, 1, 1);
        found(true, forged, outOfRange);

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.refusalReason()).isEqualTo(RefusalReason.EVIDENCE_REJECTED);
        assertThat(r.warnings()).extracting(AnswerResult.Warning::type)
                .containsExactly(WarningType.PASSAGE_MISMATCH, WarningType.PASSAGE_MISMATCH);
    }

    @Test
    void headingsAndTitleComeFromTheVerifiedOriginalNotTheIndex() {
        found(true, PAY);
        model.reply("30 日内[1]。");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.citations().getFirst().section()).isEqualTo("采购合同 / 第二条 价格与付款");
        assertThat(r.citations().getFirst().title()).isEqualTo("contract-1");
        assertThat(model.last.messages().getFirst().text())
                .contains("文档=\"contract-1\" 章节=\"采购合同 / 第二条 价格与付款\"");
    }

    @Test
    void aChangedHeadingInTheIndexIsLeftOut() {
        // Text, offsets and hash are authentic; only the indexed heading was changed, which alters the meaning.
        SearchHit relabelled = new SearchHit(1, PAY.chunkId(), PAY.docId(), 1, 1, "CONTRACT", PAY.title(),
                "采购合同 / 第九条 融资期限", PAY.text(), PAY.startOffset(), PAY.endOffset(), PAY.contentHash(), 0.03,
                0.9, null, 1, 1);
        found(true, relabelled, LIMIT);
        model.reply("须委员会审批[1]。");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.citations()).extracting(AnswerResult.Citation::docId).containsExactly("policy-1");
        assertThat(r.warnings()).extracting(AnswerResult.Warning::type).containsExactly(WarningType.PASSAGE_MISMATCH);
        assertThat(model.last.messages().getFirst().text()).doesNotContain("融资期限").doesNotContain("30 日");
    }

    @Test
    void aChangedTitleInTheIndexIsLeftOut() {
        SearchHit retitled = new SearchHit(1, PAY.chunkId(), PAY.docId(), 1, 1, "CONTRACT", "融资合同",
                PAY.section(), PAY.text(), PAY.startOffset(), PAY.endOffset(), PAY.contentHash(), 0.03, 0.9, null, 1, 1);
        found(true, retitled);

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.refusalReason()).isEqualTo(RefusalReason.EVIDENCE_REJECTED);
        assertThat(r.warnings()).extracting(AnswerResult.Warning::type).containsExactly(WarningType.PASSAGE_MISMATCH);
    }

    @Test
    void passageCutFromAnotherContentIsLeftOut() {
        SearchHit otherHash = new SearchHit(1, PAY.chunkId(), PAY.docId(), 1, 1, "CONTRACT", "t", "s", PAY.text(),
                PAY.startOffset(), PAY.endOffset(), "0".repeat(64), 0.03, 0.9, null, 1, 1);
        found(true, otherHash);

        assertThat(service.answer("q", SearchFilter.NONE).warnings()).extracting(AnswerResult.Warning::type)
                .containsExactly(WarningType.PASSAGE_MISMATCH);
    }

    @Test
    void versionMissingFromTheRegistryIsLeftOut() {
        when(documents.findVersion("policy-1", 1)).thenReturn(Optional.empty());
        found(true, LIMIT);

        assertThat(service.answer("q", SearchFilter.NONE).warnings()).extracting(AnswerResult.Warning::type)
                .containsExactly(WarningType.VERSION_UNKNOWN);
    }

    @Test
    void notYetAnchoredDocumentIsUsedButMarked() {
        register("contract-2", 1, CONTRACT, false);
        SearchHit fresh = hit(1, "contract-2", CONTRACT, PAY.text(), 0.9);
        found(true, fresh, LIMIT);
        model.reply("30 日内[1]，500 万元以上审批[2]。");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.answered()).isTrue();
        assertThat(r.citations()).extracting(AnswerResult.Citation::verification)
                .containsExactly(Verification.NOT_ANCHORED, Verification.VERIFIED);
        assertThat(r.warnings()).singleElement().satisfies(w -> {
            assertThat(w.type()).isEqualTo(WarningType.DOCUMENT_NOT_ANCHORED);
            assertThat(w.docId()).isEqualTo("contract-2");
        });
    }

    @Test
    void notAnchoredWarningOnlyForCitedDocuments() {
        register("contract-2", 1, CONTRACT, false);
        found(true, LIMIT, hit(2, "contract-2", CONTRACT, PAY.text(), 0.5));
        model.reply("500 万元以上审批[1]。");

        assertThat(service.answer("q", SearchFilter.NONE).warnings()).isEmpty();
    }

    @Test
    void ledgerDownFailsInsteadOfAnsweringUnverified() {
        org.mockito.Mockito.doThrow(new LedgerUnavailableException("down", null)).when(ledger).verify(any(), any());
        found(true, PAY, LIMIT);

        assertThatThrownBy(() -> service.answer("q", SearchFilter.NONE))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(KnowledgeErrorCode.LEDGER_UNAVAILABLE));
        assertThat(model.calls).isZero();
    }

    @Test
    void storeDownFailsToo() {
        store.setDown(true);
        found(true, PAY);

        assertThatThrownBy(() -> service.answer("q", SearchFilter.NONE))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(KnowledgeErrorCode.STORAGE_UNAVAILABLE));
    }

    @Test
    void eachVersionIsVerifiedOnce() {
        found(true, PAY, TEMP, LIMIT);
        model.reply("x[1]");

        service.answer("q", SearchFilter.NONE);

        verify(documents).findVersion("contract-1", 1);
        verify(ledger, org.mockito.Mockito.times(2)).verify(any(), any());
    }

    // ---- refusals -------------------------------------------------------------------------------

    @Test
    void nothingFoundIsRefusedWithoutTheModel() {
        found(true);

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.answered()).isFalse();
        assertThat(r.refusalReason()).isEqualTo(RefusalReason.NO_EVIDENCE);
        assertThat(model.calls).isZero();
    }

    @Test
    void lowRelevanceIsRefusedWithoutTheModelOrTheLedger() {
        found(true, hit(1, "contract-1", CONTRACT, PAY.text(), 0.29));

        AnswerResult r = service.answer("今天天气怎么样", SearchFilter.NONE);

        assertThat(r.refusalReason()).isEqualTo(RefusalReason.NO_EVIDENCE);
        assertThat(model.calls).isZero();
        org.mockito.Mockito.verifyNoInteractions(ledger);
    }

    @Test
    void theRelevanceGateLooksAtTheBestChunkScoreNotTheFirstHit() {
        // Since T209 the first hit can be first for its document score while its own chunk score is low.
        found(true, hit(1, "contract-1", CONTRACT, PAY.text(), 0.2), hit(2, "contract-1", CONTRACT, PAY.text(), 0.8));
        model.reply("账期 30 天 [2]");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.refusalReason()).isNotEqualTo(RefusalReason.NO_EVIDENCE);
        assertThat(model.calls).isEqualTo(1);
    }

    @Test
    void modelDeclines() {
        found(true, PAY);
        model.reply("NO_ANSWER");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.answered()).isFalse();
        assertThat(r.refusalReason()).isEqualTo(RefusalReason.MODEL_DECLINED);
        assertThat(r.answer()).isEqualTo(AnswerService.REFUSAL);
        assertThat(r.citations()).isEmpty();
    }

    @Test
    void emptyAnswerCountsAsDeclined() {
        found(true, PAY);
        model.reply("  ");

        assertThat(service.answer("q", SearchFilter.NONE).refusalReason()).isEqualTo(RefusalReason.MODEL_DECLINED);
    }

    @Test
    void sayingOnlyThatTheDocumentsLackItCountsAsDeclined() {
        found(true, PAY);
        model.reply("资料中没有关于运输保险的约定。");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.refusalReason()).isEqualTo(RefusalReason.MODEL_DECLINED);
        assertThat(r.answer()).isEqualTo(AnswerService.REFUSAL);
    }

    @Test
    void aPartialAnswerKeepsTheSentenceOnWhatIsMissing() {
        found(true, PAY);
        model.reply("付款期限为 30 日[1]；资料中没有坏果率上限。");
        List<String> pieces = new ArrayList<>();

        AnswerResult r = service.answer("q", SearchFilter.NONE, pieces::add);

        assertThat(r.answered()).isTrue();
        assertThat(r.answer()).isEqualTo("付款期限为 30 日[1]；资料中没有坏果率上限。").isEqualTo(String.join("", pieces));
        assertThat(r.citations()).hasSize(1);
    }

    @Test
    void answerWithoutCitationsIsRefused() {
        found(true, PAY);
        model.reply("根据一般惯例，付款期限是 60 天。");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.answered()).isFalse();
        assertThat(r.refusalReason()).isEqualTo(RefusalReason.NO_CITATION);
        assertThat(r.answer()).isEqualTo(AnswerService.REFUSAL);
    }

    @Test
    void answerCitingOnlyUnknownNumbersIsRefused() {
        found(true, PAY);
        model.reply("60 天[5]。");

        AnswerResult r = service.answer("q", SearchFilter.NONE);

        assertThat(r.refusalReason()).isEqualTo(RefusalReason.NO_CITATION);
        assertThat(r.warnings()).extracting(AnswerResult.Warning::type).containsExactly(WarningType.UNKNOWN_CITATION);
    }

    // ---- streaming (T622) -----------------------------------------------------------------------

    @Test
    void piecesAddUpToTheFinalAnswerWhereverTheModelCutsIt() {
        found(true, PAY, TEMP, LIMIT);
        String raw = " 付款期限为 30 日 [3, 1]。\n依据【9】见合同[1][2]，数组 a[0 除外 NO 😀。\n";
        for (int size = 1; size <= raw.length(); size++) {
            model.reply(raw);
            model.pieceSize = size;
            List<String> pieces = new ArrayList<>();

            AnswerResult r = service.answer("q", SearchFilter.NONE, pieces::add);

            assertThat(r.answered()).isTrue();
            assertThat(String.join("", pieces)).as("pieces of %d", size).isEqualTo(r.answer());
            assertThat(pieces).noneMatch(p -> Character.isHighSurrogate(p.charAt(p.length() - 1)));
            assertThat(r).isEqualTo(service.answer("q", SearchFilter.NONE));
        }
    }

    @Test
    void nothingIsShownBeforeTheFirstValidCitation() {
        found(true, PAY);
        model.pieceSize = 1;
        model.reply("期限为 30 日[9]，见合同[1]。");
        List<String> pieces = new ArrayList<>();
        service.answer("q", SearchFilter.NONE, pieces::add);
        assertThat(pieces).startsWith("期限为 30 日，见合同[1]");

        pieces.clear();
        model.reply("期限为 30 日[9]，没有依据。");
        AnswerResult r = service.answer("q", SearchFilter.NONE, pieces::add);
        assertThat(r.refusalReason()).isEqualTo(RefusalReason.NO_CITATION);
        assertThat(pieces).isEmpty();
    }

    @Test
    void aRefusalIsNeverShownAsText() {
        found(true, PAY);
        model.pieceSize = 1;
        List<String> pieces = new ArrayList<>();
        model.reply(AnswerPrompt.NO_ANSWER);
        assertThat(service.answer("q", SearchFilter.NONE, pieces::add).answered()).isFalse();
        assertThat(pieces).isEmpty();

        // A refusal after a cited sentence: the reader has the sentence, and the result takes it back.
        model.reply("单价见合同[1]。" + AnswerPrompt.NO_ANSWER + "补充");
        AnswerResult r = service.answer("q", SearchFilter.NONE, pieces::add);
        assertThat(r.refusalReason()).isEqualTo(RefusalReason.MODEL_DECLINED);
        assertThat(String.join("", pieces)).isEqualTo("单价见合同[1]。");
    }

    @Test
    void withoutEvidenceTheModelIsNotAskedToStream() {
        found(true);
        List<String> pieces = new ArrayList<>();
        assertThat(service.answer("q", SearchFilter.NONE, pieces::add).refusalReason()).isEqualTo(RefusalReason.NO_EVIDENCE);
        assertThat(pieces).isEmpty();
        assertThat(model.calls).isZero();
    }

    @Test
    void aStreamThatBreaksOffIsUnavailable() {
        found(true, PAY);
        model.pieceSize = 1;
        model.reply("单价见合同[1]。");
        model.failAfterText = true;
        List<String> pieces = new ArrayList<>();
        assertThatThrownBy(() -> service.answer("q", SearchFilter.NONE, pieces::add))
                .isInstanceOf(AnswerUnavailableException.class);
        assertThat(pieces).isNotEmpty();
    }

    @Test
    void theReadersFailureEndsTheAnswer() {
        found(true, PAY);
        model.reply("单价见合同[1]。");
        IllegalStateException gone = new IllegalStateException("gone");
        assertThatThrownBy(() -> service.answer("q", SearchFilter.NONE, piece -> {
            throw gone;
        })).isSameAs(gone);
    }

    // ---- failures -------------------------------------------------------------------------------

    @Test
    void modelFailureIsUnavailableNotAMadeUpAnswer() {
        found(true, PAY);
        model.fail(ModelClientException.Kind.UNAVAILABLE);

        assertThatThrownBy(() -> service.answer("q", SearchFilter.NONE))
                .isInstanceOf(AnswerUnavailableException.class).hasMessageContaining("UNAVAILABLE");
    }

    @Test
    void searchErrorsPropagate() {
        when(search.search(anyString(), anyInt(), any())).thenThrow(new SearchUnavailableException("es down", null));
        assertThatThrownBy(() -> service.answer("q", SearchFilter.NONE)).isInstanceOf(SearchUnavailableException.class);

        org.mockito.Mockito.doThrow(new IllegalArgumentException("blank")).when(search)
                .search(anyString(), anyInt(), any());
        assertThatThrownBy(() -> service.answer(" ", SearchFilter.NONE)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void passagesAreCappedByTheSearchLimit() {
        AnswerService wide = new AnswerService(search, documents, new DocumentVerifier(store, ledger), model,
                new AnswerProperties(50, 0.3, 800, 0));
        found(true);

        wide.answer("q", SearchFilter.NONE);

        verify(search).search(anyString(), eq(20), any());
    }

    @Test
    void settingsAreValidated() {
        assertThatThrownBy(() -> new AnswerProperties(0, 0.3, 800, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AnswerProperties(8, 1.5, 800, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AnswerProperties(8, 0.3, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AnswerProperties(8, 0.3, 800, 2)).isInstanceOf(IllegalArgumentException.class);
    }

    /** Answers with a scripted text and records what it was asked. */
    private static final class ScriptedModel implements ModelClient {

        private String text = "";
        private String finish = "stop";
        private ModelClientException.Kind failure;
        private ChatRequest last;
        private int calls;
        private int pieceSize = Integer.MAX_VALUE;
        private boolean failAfterText;
        private final List<ChatRequest> requests = new ArrayList<>();

        void reply(String answer) {
            reply(answer, "stop");
        }

        void reply(String answer, String finishReason) {
            this.text = answer;
            this.finish = finishReason;
        }

        void fail(ModelClientException.Kind kind) {
            this.failure = kind;
        }

        @Override
        public ChatResult chat(ChatRequest request) {
            calls++;
            last = request;
            requests.add(request);
            if (failure != null) {
                throw new ModelClientException(failure, ModelProvider.QWEN, 503, "simulated", null);
            }
            return new ChatResult(text, ModelProvider.QWEN, "scripted", finish, TokenUsage.NONE, Duration.ZERO);
        }

        @Override
        public ChatResult chatStream(ChatRequest request, Consumer<String> onText) {
            ChatResult result = chat(request);
            for (int i = 0; i < text.length();) {
                int end = (int) Math.min(text.length(), (long) i + pieceSize);
                onText.accept(text.substring(i, end));
                i = end;
            }
            if (failAfterText) {
                throw new ModelClientException(ModelClientException.Kind.UNAVAILABLE, ModelProvider.QWEN, 0,
                        "simulated", null);
            }
            return result;
        }

        @Override
        public EmbeddingResult embed(EmbeddingRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ToolChatResult chatWithTools(ToolChatRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RerankResult rerank(RerankRequest request) {
            throw new UnsupportedOperationException();
        }
    }
}
