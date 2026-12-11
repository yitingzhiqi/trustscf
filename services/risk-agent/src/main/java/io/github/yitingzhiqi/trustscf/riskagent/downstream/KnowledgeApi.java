package io.github.yitingzhiqi.trustscf.riskagent.downstream;

import java.util.List;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.PostExchange;

/** knowledge's question answering (T204/T209): answers only from verified documents, with citations. */
public interface KnowledgeApi {

    /** @param docType {@code CONTRACT}, {@code POLICY}, {@code OTHER}, or {@code null} for all */
    record AnswerBody(String question, String docType) {
    }

    record Citation(int number, String docId, int version, String title, String section, String text,
            String verification) {
    }

    record Warning(String type, String docId, Integer version, String message) {
    }

    record AnswerResult(boolean answered, String answer, String refusalReason, List<Citation> citations,
            List<Warning> warnings) {
    }

    /** Reads only; knowledge needs no idempotency key for it. */
    @PostExchange("/api/knowledge/answer")
    AnswerResult answer(@RequestBody AnswerBody body);
}
