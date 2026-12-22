package io.github.yitingzhiqi.trustscf.knowledge.web;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.common.web.RequestIdFilter;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerService;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerUnavailableException;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchFilter;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchUnavailableException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * Grounded question answering over the latest indexed documents (T206, ADR-0018). Read-only: repeating a request
 * changes nothing, so no idempotency key is needed; the answer may differ between calls only as the model or the
 * documents change.
 */
@Tag(name = "Answers", description = "Grounded question answering")
@RestController
@RequestMapping("/api/knowledge")
class AnswerController {

    private static final Logger log = LoggerFactory.getLogger(AnswerController.class);

    private final AnswerService answers;
    private final JsonMapper json;

    AnswerController(AnswerService answers, JsonMapper json) {
        this.answers = answers;
        this.json = json;
    }

    /**
     * @param docType only this type of document, or {@code null} for all
     * @param docIds only these documents, or {@code null}/empty for all
     */
    record AnswerBody(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String question,
            DocumentType docType, List<String> docIds) {
    }

    @Operation(summary = "Ask a question",
            description = "Read-only. Answers only from the documents, with citations. Refusals and conflicting "
                    + "sources are normal answers (200).")
    @ApiResponse(responseCode = "200", description = "The answer, or a refusal with its reason")
    @ApiResponse(responseCode = "400", description = "Empty or oversized question")
    @ApiResponse(responseCode = "503", description = "The keyword index or the model cannot be reached; retry later")
    @PostMapping("/answer")
    AnswerResult answer(@RequestBody AnswerBody body) {
        return translated(() -> answers.answer(body.question(), new SearchFilter(body.docType(), body.docIds())));
    }

    /**
     * Written on the request thread. The response is committed by its first event, so whatever fails before that
     * (a bad question, search or the ledger being down) is an ordinary HTTP error.
     */
    @Operation(summary = "Ask a question and get the answer while it is written",
            description = "As `POST /api/knowledge/answer`, as server-sent events. `delta` events carry pieces of the "
                    + "answer (`{\"text\"}`), starting with its first citation. The last event is `result`, the same "
                    + "object the other endpoint returns; it replaces the text so far, which may turn out to be a "
                    + "refusal. If the model fails midway the last event is `error` (`{status, title, detail, code, requestId}`) "
                    + "instead, and the text so far must be discarded.")
    @ApiResponse(responseCode = "200", description = "`delta` events, then one `result` or `error` event",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE, schema = @Schema(type = "string")))
    @ApiResponse(responseCode = "400", description = "Empty or oversized question")
    @ApiResponse(responseCode = "503", description = "The keyword index or the model cannot be reached; retry later")
    @PostMapping("/answer/stream")
    void stream(@RequestBody AnswerBody body, HttpServletRequest request, HttpServletResponse response) {
        AnswerEvents events = new AnswerEvents(response, json);
        try {
            events.result(translated(() -> answers.answer(body.question(),
                    new SearchFilter(body.docType(), body.docIds()), events::delta)));
        } catch (AnswerEvents.CallerGone e) {
            // Leaving the page is not a failure, and there is nobody to tell.
            log.info("knowledge answer stream closed by the caller");
        } catch (RuntimeException e) {
            if (!events.started()) {
                throw e;
            }
            events.error(e, RequestIdFilter.current(request));
        }
    }

    private static AnswerResult translated(Supplier<AnswerResult> answer) {
        try {
            return answer.get();
        } catch (IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_FAILED, e.getMessage());
        } catch (SearchUnavailableException e) {
            throw new BusinessException(KnowledgeErrorCode.SEARCH_UNAVAILABLE, e.getMessage(), e);
        } catch (AnswerUnavailableException e) {
            throw new BusinessException(KnowledgeErrorCode.ANSWER_UNAVAILABLE, e.getMessage(), e);
        }
    }
}
