package io.github.yitingzhiqi.trustscf.rageval;

import io.github.yitingzhiqi.trustscf.rageval.EvalQuestion.DocRef;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import tools.jackson.databind.JsonNode;

/** Runs every question through search, answer, the rule check and (when given) the judge. */
public final class Evaluator {

    private final KnowledgeClient knowledge;
    private final Judge judge;
    private final int topK;
    private final Map<DocRef, JsonNode> chunkCache = new ConcurrentHashMap<>();

    /** @param judge null to score by rules only */
    public Evaluator(KnowledgeClient knowledge, Judge judge, int topK) {
        this.knowledge = knowledge;
        this.judge = judge;
        this.topK = topK;
    }

    /** Results in question order; {@code concurrency} questions are in flight at once. */
    public List<QuestionResult> run(List<EvalQuestion> questions, int concurrency, PrintStream progress) {
        try (ExecutorService pool = Executors.newFixedThreadPool(concurrency)) {
            List<Future<QuestionResult>> futures = new ArrayList<>();
            for (EvalQuestion q : questions) {
                futures.add(pool.submit(() -> {
                    QuestionResult r = evaluate(q);
                    synchronized (progress) {
                        progress.printf("%-58s %-12s rule=%-5s judge=%s%s%n", r.id(),
                                r.answered() ? "answered" : r.refusalReason(), r.ruleCorrect(), r.judgeCorrect(),
                                r.error() == null ? "" : " error=" + r.error());
                    }
                    return r;
                }));
            }
            List<QuestionResult> results = new ArrayList<>();
            for (Future<QuestionResult> f : futures) {
                results.add(f.get());
            }
            return results;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(e.getCause());
        }
    }

    private static Integer min(Integer current, JsonNode rank) {
        if (!rank.isNumber()) {
            return current;
        }
        return current == null ? rank.asInt() : Math.min(current, rank.asInt());
    }

    QuestionResult evaluate(EvalQuestion q) {
        KnowledgeClient.Timed search = knowledge.search(q.question(), topK);
        KnowledgeClient.Timed answer = knowledge.answer(q.question());
        String error = null;
        if (search.status() != 200) {
            error = "search HTTP " + search.status() + " " + search.body().path("code").asString("");
        } else if (answer.status() != 200) {
            error = "answer HTTP " + answer.status() + " " + answer.body().path("code").asString("");
        }

        JsonNode hits = search.status() == 200 ? search.body().path("hits") : null;
        boolean reranked = hits != null && search.body().path("reranked").asBoolean();
        // The best chunk score, not the first hit's: since T209 hits are ordered by chunk plus document score.
        Double topScore = null;
        if (reranked) {
            for (JsonNode h : hits) {
                if (h.path("rerankScore").isNumber()) {
                    topScore = topScore == null ? h.path("rerankScore").asDouble()
                            : Math.max(topScore, h.path("rerankScore").asDouble());
                }
            }
        }
        Integer goldRank = null;
        Integer goldVector = null;
        Integer goldKeyword = null;
        Integer goldFused = null;
        Boolean allDocs = null;
        if (hits != null && q.category() != EvalQuestion.Category.UNANSWERABLE) {
            Set<String> seen = new HashSet<>();
            for (JsonNode h : hits) {
                DocRef ref = new DocRef(h.path("docId").asString(), h.path("version").asInt());
                seen.add(ref.docId() + ":v" + ref.version());
                if (q.expectedDocs().contains(ref) && (q.category() == EvalQuestion.Category.CROSS
                        || AnswerMatcher.matches(h.path("text").asString(), q.matchers()))) {
                    if (goldRank == null) {
                        goldRank = h.path("rank").asInt();
                    }
                    // Each route's best rank over every matching hit, not only the first one after reranking.
                    goldVector = min(goldVector, h.path("vectorRank"));
                    goldKeyword = min(goldKeyword, h.path("keywordRank"));
                }
            }
            JsonNode debug = search.body().path("debug");
            if (q.category() != EvalQuestion.Category.CROSS && debug.isObject()) {
                // Each route's own rank of the best gold chunk, whether or not it reached the returned hits.
                Set<String> gold = goldChunks(q);
                if (gold == null) {
                    // Without the gold chunks the route ranks are unknown, not misses.
                    goldVector = null;
                    goldKeyword = null;
                    if (error == null) {
                        error = "chunks lookup failed";
                    }
                } else {
                    goldVector = bestRank(debug.path("vector"), gold);
                    goldKeyword = bestRank(debug.path("keyword"), gold);
                    goldFused = fusedRank(debug.path("fused"), gold);
                }
            }
            if (q.category() == EvalQuestion.Category.CROSS) {
                allDocs = q.expectedDocs().stream().allMatch(d -> seen.contains(d.docId() + ":v" + d.version()));
                goldRank = null;
                goldVector = null;
                goldKeyword = null;
            }
        }

        boolean answered = false;
        String refusal = null;
        String text = null;
        List<Judge.Passage> citations = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (answer.status() == 200) {
            JsonNode a = answer.body();
            answered = a.path("answered").asBoolean();
            refusal = a.path("refusalReason").isString() ? a.path("refusalReason").asString() : null;
            text = a.path("answer").asString("");
            for (JsonNode c : a.path("citations")) {
                citations.add(new Judge.Passage(c.path("number").asInt(), c.path("docId").asString(),
                        c.path("version").asInt(), c.path("section").asString(""), c.path("text").asString("")));
            }
            for (JsonNode w : a.path("warnings")) {
                warnings.add(w.path("type").asString());
            }
        }

        boolean ruleCorrect;
        Boolean citesExpected = null;
        Double precision = null;
        if (error != null) {
            ruleCorrect = false;
        } else if (!q.answerable()) {
            ruleCorrect = !answered;
        } else {
            ruleCorrect = answered && AnswerMatcher.matches(text, q.matchers());
            if (answered) {
                long fromExpected = citations.stream()
                        .filter(c -> q.expectedDocs().contains(new DocRef(c.docId(), c.version()))).count();
                citesExpected = fromExpected > 0;
                precision = citations.isEmpty() ? 0.0 : (double) fromExpected / citations.size();
            }
        }

        Judge.Verdict verdict = null;
        Boolean judgeCorrect = null;
        if (judge != null && error == null) {
            if (!answered) {
                // A refusal needs no model to grade: right exactly when the documents have no answer.
                judgeCorrect = !q.answerable();
            } else {
                verdict = judge.judge(q.question(), q.expectedAnswer(), text, citations);
                judgeCorrect = verdict.answerCorrect();
            }
        }
        return new QuestionResult(q.id(), q.category(), q.question(), q.expectedAnswer(), q.expectedDocs(), topScore,
                reranked, goldRank, goldVector, goldKeyword, goldFused, allDocs, search.millis(), answered, refusal,
                text, citations, warnings, answer.millis(), ruleCorrect, citesExpected, precision, judgeCorrect,
                verdict, error);
    }

    /**
     * Chunk ids of the expected versions whose text satisfies the matchers, or {@code null} when a chunk list
     * could not be read. Only successful lookups are cached, so a transient failure costs one question, not the
     * rest of the run.
     */
    private Set<String> goldChunks(EvalQuestion q) {
        Set<String> gold = new HashSet<>();
        for (DocRef ref : q.expectedDocs()) {
            JsonNode chunks = chunkCache.get(ref);
            if (chunks == null) {
                KnowledgeClient.Timed t = knowledge.chunks(ref.docId(), ref.version());
                if (t.status() != 200 || !t.body().isArray()) {
                    return null;
                }
                chunks = t.body();
                chunkCache.put(ref, chunks);
            }
            for (JsonNode c : chunks) {
                if (AnswerMatcher.matches(c.path("text").asString(), q.matchers())) {
                    gold.add(c.path("chunkId").asString());
                }
            }
        }
        return gold;
    }

    static Integer bestRank(JsonNode route, Set<String> gold) {
        for (JsonNode h : route) {
            if (gold.contains(h.path("chunkId").asString())) {
                return h.path("rank").asInt();
            }
        }
        return null;
    }

    /** Rank among the fused hits that survived the version fence. */
    static Integer fusedRank(JsonNode fused, Set<String> gold) {
        int rank = 0;
        for (JsonNode h : fused) {
            if (h.path("stale").asBoolean(false)) {
                continue;
            }
            rank++;
            if (gold.contains(h.path("chunkId").asString())) {
                return rank;
            }
        }
        return null;
    }
}
