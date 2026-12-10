package io.github.yitingzhiqi.trustscf.rageval;

import io.github.yitingzhiqi.trustscf.rageval.EvalQuestion.Category;
import io.github.yitingzhiqi.trustscf.rageval.EvalQuestion.DocRef;
import java.util.List;

/**
 * Everything measured for one question; written to {@code results.json}.
 *
 * @param topRerankScore best rerank score of the search, null when the search was not reranked
 * @param goldRank rank (1-based) of the first hit from an expected document version whose text satisfies the
 *                 matchers; null when none of the returned hits does (FACT and REVISION only)
 * @param goldVectorRank / goldKeywordRank the best rank, in each retrieval route's own candidate list, of any
 *                 returned hit that is gold. Only hits that survived fusion, reranking and the top-k cut are seen
 *                 (knowledge does not expose the raw route lists), so a miss here is a lower bound of route recall
 * @param allDocsFound CROSS only: every expected document appears among the hits
 * @param ruleCorrect answerable: answered and every matcher found; unanswerable: refused
 * @param citesExpected answered answerable questions: at least one citation is from an expected document version
 * @param citationPrecision answered answerable questions: share of citations from expected document versions
 * @param judgeCorrect the judge's verdict; for a refusal decided without a call (refused answerable: false,
 *                     refused unanswerable: true); null without a judge or when it failed
 * @param error knowledge failure for this question (HTTP status and code), or null
 */
public record QuestionResult(String id, Category category, String question, String expectedAnswer,
        List<DocRef> expectedDocs, Double topRerankScore, boolean reranked, Integer goldRank, Integer goldVectorRank,
        Integer goldKeywordRank, Boolean allDocsFound, long searchMillis, boolean answered, String refusalReason,
        String answer, List<Judge.Passage> citations, List<String> warnings, long answerMillis, boolean ruleCorrect,
        Boolean citesExpected, Double citationPrecision, Boolean judgeCorrect, Judge.Verdict judge, String error) {

    public QuestionResult {
        expectedDocs = List.copyOf(expectedDocs);
        citations = List.copyOf(citations);
        warnings = List.copyOf(warnings);
    }

    public boolean answerable() {
        return category != Category.UNANSWERABLE;
    }

    /** Refused before the model was called because the best rerank score was under the threshold. */
    public boolean gated() {
        return !answered && "NO_EVIDENCE".equals(refusalReason);
    }
}
