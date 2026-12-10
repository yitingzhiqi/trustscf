package io.github.yitingzhiqi.trustscf.knowledge.web;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerService;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerUnavailableException;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchFilter;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchUnavailableException;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Grounded question answering over the latest indexed documents (T206, ADR-0018). Read-only: repeating a request
 * changes nothing, so no idempotency key is needed; the answer may differ between calls only as the model or the
 * documents change.
 */
@RestController
@RequestMapping("/api/knowledge")
class AnswerController {

    private final AnswerService answers;

    AnswerController(AnswerService answers) {
        this.answers = answers;
    }

    /**
     * @param docType only this type of document, or {@code null} for all
     * @param docIds only these documents, or {@code null}/empty for all
     */
    record AnswerBody(String question, DocumentType docType, List<String> docIds) {
    }

    @PostMapping("/answer")
    AnswerResult answer(@RequestBody AnswerBody body) {
        try {
            return answers.answer(body.question(), new SearchFilter(body.docType(), body.docIds()));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_FAILED, e.getMessage());
        } catch (SearchUnavailableException e) {
            throw new BusinessException(KnowledgeErrorCode.SEARCH_UNAVAILABLE, e.getMessage(), e);
        } catch (AnswerUnavailableException e) {
            throw new BusinessException(KnowledgeErrorCode.ANSWER_UNAVAILABLE, e.getMessage(), e);
        }
    }
}
