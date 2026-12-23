package io.github.yitingzhiqi.trustscf.knowledge.answer;

import io.github.yitingzhiqi.trustscf.common.ai.ChatMessage;
import io.github.yitingzhiqi.trustscf.common.ai.ChatRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.knowledge.anchor.DocumentVerifier;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult.Citation;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult.RefusalReason;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult.Verification;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult.Warning;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult.WarningType;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.index.Chunk;
import io.github.yitingzhiqi.trustscf.knowledge.index.MarkdownChunker;
import io.github.yitingzhiqi.trustscf.knowledge.search.HybridSearchService;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchFilter;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchHit;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Grounded question answering (T206, ADR-0018): search, verify every document the evidence comes from against the
 * chain, let the chat model answer from the verified passages only, and accept the answer only when it cites them.
 *
 * <p>Two refusal gates: before the model (nothing found, best rerank score too low, or every passage rejected by
 * verification) and after it (the model says it cannot answer, or cites nothing). Verification policy (user
 * decision 2026-12-10): a document whose original no longer matches the chain, or is missing, is left out and
 * reported; a document not anchored yet is used and its citations say so; when the ledger or the object store
 * cannot be asked the request fails rather than answering unverified. Question and answer text are never logged.
 */
@Service
public class AnswerService {

    static final String REFUSAL = "根据现有资料无法回答该问题。";

    private static final Logger log = LoggerFactory.getLogger(AnswerService.class);

    private final HybridSearchService search;
    private final DocumentRepository documents;
    private final DocumentVerifier verifier;
    private final ModelClient model;
    private final AnswerProperties properties;

    public AnswerService(HybridSearchService search, DocumentRepository documents, DocumentVerifier verifier,
            ModelClient model, AnswerProperties properties) {
        this.search = search;
        this.documents = documents;
        this.verifier = verifier;
        this.model = model;
        this.properties = properties;
    }

    /** The answer in one piece; see {@link #answer(String, SearchFilter, Consumer)}. */
    public AnswerResult answer(String question, SearchFilter filter) {
        return answer(question, filter, null);
    }

    /**
     * Answers from the documents and hands over the text while the model writes it (ADR-0046), on the calling thread.
     * The pieces are already cleaned up: markers are renumbered and unknown ones dropped, so for an answered question
     * they add up to {@link AnswerResult#answer()}. Nothing is handed over before the first valid citation. The
     * result can still be a refusal after that; it replaces whatever was handed over.
     *
     * @param onText receives the pieces, or {@code null} to ask the model for the whole answer at once
     * @throws IllegalArgumentException for a bad question or filter
     * @throws io.github.yitingzhiqi.trustscf.knowledge.search.SearchUnavailableException when search cannot run
     * @throws io.github.yitingzhiqi.trustscf.common.core.error.BusinessException when the ledger or object store
     *         cannot be asked (verification is not skipped)
     * @throws AnswerUnavailableException when the chat model fails, also halfway through the answer
     */
    public AnswerResult answer(String question, SearchFilter filter, Consumer<String> onText) {
        long start = System.nanoTime();
        int topK = Math.min(properties.passages(), search.properties().maxTopK());
        SearchResult found = search.search(question, topK, filter);
        String q = question.strip();
        List<Warning> warnings = new ArrayList<>();

        List<SearchHit> hits = found.hits();
        // The best chunk score among the passages, not the first hit's: since T209 hits are ordered by chunk plus
        // document score, and the threshold is about whether any passage is relevant at all.
        // A stand-in's scores are on another scale: then only the model decides whether the passages answer.
        if (hits.isEmpty() || found.calibratedScores() && bestRerankScore(hits) < properties.minRerankScore()) {
            return finish(refusal(RefusalReason.NO_EVIDENCE, warnings, found), found, 0, start);
        }

        List<Evidence> evidence = verify(hits, warnings);
        if (evidence.isEmpty()) {
            return finish(refusal(RefusalReason.EVIDENCE_REJECTED, warnings, found), found, 0, start);
        }

        List<AnswerPrompt.Passage> passages = new ArrayList<>();
        for (int i = 0; i < evidence.size(); i++) {
            Evidence e = evidence.get(i);
            passages.add(new AnswerPrompt.Passage(i + 1, e.title(), e.section(), e.hit().text()));
        }
        ChatRequest request = new ChatRequest(null, AnswerPrompt.SYSTEM,
                List.of(ChatMessage.user(AnswerPrompt.user(q, passages))), properties.maxTokens(),
                properties.temperature());
        AnswerDraft draft = onText == null ? null : new AnswerDraft(onText, evidence.size());
        ChatResult reply;
        try {
            reply = draft == null ? model.chat(request) : model.chatStream(request, draft::add);
        } catch (ModelClientException e) {
            throw new AnswerUnavailableException("chat model failed: " + e.kind(), e);
        }
        String text = reply.text() == null ? "" : reply.text().strip();
        if (text.isEmpty() || AnswerPrompt.declined(text)) {
            return finish(refusal(RefusalReason.MODEL_DECLINED, warnings, found), found, evidence.size(), start);
        }
        AnswerPrompt.Parsed parsed = AnswerPrompt.parse(text, evidence.size());
        for (int n : parsed.unknown()) {
            warnings.add(new Warning(WarningType.UNKNOWN_CITATION, null, null,
                    "The answer cited passage [" + n + "], which was not given; the marker was removed"));
        }
        if (parsed.cited().isEmpty()) {
            RefusalReason reason = AnswerPrompt.onlySaysMissing(parsed.text())
                    ? RefusalReason.MODEL_DECLINED : RefusalReason.NO_CITATION;
            return finish(refusal(reason, warnings, found), found, evidence.size(), start);
        }
        if (draft != null) {
            draft.finish();
        }
        if (reply.truncated()) {
            warnings.add(new Warning(WarningType.ANSWER_TRUNCATED, null, null,
                    "The answer reached the token limit and may be incomplete"));
        }
        List<Citation> citations = new ArrayList<>();
        for (int given : parsed.cited()) {
            Evidence e = evidence.get(given - 1);
            SearchHit h = e.hit();
            citations.add(new Citation(citations.size() + 1, h.chunkId(), h.docId(), h.version(), e.title(),
                    e.section(), h.text(), h.startOffset(), h.endOffset(), h.contentHash(), e.verification()));
        }
        // Only warn about unanchored documents that the answer actually rests on.
        citations.stream().filter(c -> c.verification() == Verification.NOT_ANCHORED)
                .map(c -> Map.entry(c.docId(), c.version())).distinct()
                .forEach(v -> warnings.add(new Warning(WarningType.DOCUMENT_NOT_ANCHORED, v.getKey(), v.getValue(),
                        "Not on chain yet: the passage matches the stored original, but the original cannot be "
                                + "checked against the chain until it is anchored")));
        AnswerResult result = new AnswerResult(true, parsed.text(), null, citations, warnings, found.reranked(),
                found.degraded());
        return finish(result, found, evidence.size(), start);
    }

    /**
     * A usable passage. {@code title} comes from the document registry and {@code section} is recomputed from the
     * verified original: the index's copies of both are not covered by the hash and are never shown to the model.
     */
    private record Evidence(SearchHit hit, Verification verification, String title, String section) {
    }

    private record VersionKey(String docId, int version) {
    }

    /** Checks each distinct version once, in parallel; returns the usable hits in search order. */
    private List<Evidence> verify(List<SearchHit> hits, List<Warning> warnings) {
        Map<VersionKey, List<SearchHit>> byVersion = new LinkedHashMap<>();
        for (SearchHit h : hits) {
            byVersion.computeIfAbsent(new VersionKey(h.docId(), h.version()), k -> new ArrayList<>()).add(h);
        }
        Map<VersionKey, Future<Optional<DocumentVerifier.Checked>>> checks = new LinkedHashMap<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            byVersion.keySet().forEach(k -> checks.put(k, executor.submit(() -> documents
                    .findVersion(k.docId(), k.version()).map(verifier::check))));
            Map<String, Evidence> passed = new LinkedHashMap<>();
            for (var entry : checks.entrySet()) {
                VersionKey k = entry.getKey();
                Optional<DocumentVerifier.Checked> checked = await(entry.getValue());
                judge(k, checked, byVersion.get(k), warnings).forEach(e -> passed.put(e.hit().chunkId(), e));
            }
            return hits.stream().map(h -> passed.get(h.chunkId())).filter(java.util.Objects::nonNull).toList();
        }
    }

    private static <T> T await(Future<T> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while verifying documents", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re; // BusinessException for an unreachable ledger or object store: no unverified answers
            }
            throw new IllegalStateException(e.getCause());
        }
    }

    /** One version's passages that may be used, or none (with a warning) when the version must not be used. */
    private static List<Evidence> judge(VersionKey k, Optional<DocumentVerifier.Checked> checked, List<SearchHit> hits,
            List<Warning> warnings) {
        if (checked.isEmpty()) {
            warnings.add(new Warning(WarningType.VERSION_UNKNOWN, k.docId(), k.version(),
                    "The version is not in the document registry; its passages were left out"));
            return List.of();
        }
        DocumentVerifier.Verification v = checked.get().verification();
        switch (v.status()) {
            case MISMATCH -> {
                warnings.add(new Warning(WarningType.DOCUMENT_TAMPERED, k.docId(), k.version(),
                        "The stored original no longer matches the hash anchored on chain; it was changed after "
                                + "import and its passages were left out"));
                return List.of();
            }
            case ORIGINAL_MISSING -> {
                warnings.add(new Warning(WarningType.ORIGINAL_MISSING, k.docId(), k.version(),
                        "The original is missing from the object store; its passages were left out"));
                return List.of();
            }
            default -> {
                // MATCH or NOT_ANCHORED: the original is what it is; now check the indexed passages against it.
            }
        }
        String original = new String(checked.get().original(), StandardCharsets.UTF_8);
        String title = checked.get().verification().version().title();
        Verification verification = v.status() == DocumentVerifier.Status.MATCH
                ? Verification.VERIFIED : Verification.NOT_ANCHORED;
        List<Evidence> usable = new ArrayList<>();
        for (SearchHit h : hits) {
            boolean inRange = h.startOffset() >= 0 && h.startOffset() <= h.endOffset()
                    && h.endOffset() <= original.length();
            Optional<List<String>> path = inRange
                    ? MarkdownChunker.sectionPath(original, h.startOffset(), h.endOffset()) : Optional.empty();
            // The text, its position and its headings must all be the original's; the index's own title and
            // section are not covered by the hash, so a changed heading counts as a changed passage.
            if (!v.storedHash().equals(h.contentHash()) || path.isEmpty()
                    || !original.substring(h.startOffset(), h.endOffset()).equals(h.text())
                    || !Chunk.section(path.get()).equals(h.section()) || !title.equals(h.title())) {
                warnings.add(new Warning(WarningType.PASSAGE_MISMATCH, k.docId(), k.version(),
                        "An indexed passage or its headings differ from the original; the version was left out"));
                return List.of();
            }
            usable.add(new Evidence(h, verification, title, Chunk.section(path.get())));
        }
        return usable;
    }

    private static AnswerResult refusal(RefusalReason reason, List<Warning> warnings, SearchResult found) {
        return new AnswerResult(false, REFUSAL, reason, List.of(), warnings, found.reranked(), found.degraded());
    }

    private static AnswerResult finish(AnswerResult result, SearchResult found, int evidence, long start) {
        log.info("knowledge answer hits={} evidence={} answered={} refusal={} citations={} warnings={} degraded={} "
                        + "tookMs={}", found.hits().size(), evidence, result.answered(), result.refusalReason(),
                result.citations().size(), result.warnings().stream().map(Warning::type).toList(),
                found.degraded(), (System.nanoTime() - start) / 1_000_000);
        return result;
    }

    private static double bestRerankScore(List<SearchHit> hits) {
        return hits.stream().map(SearchHit::rerankScore).filter(java.util.Objects::nonNull)
                .mapToDouble(Double::doubleValue).max().orElse(0);
    }
}
