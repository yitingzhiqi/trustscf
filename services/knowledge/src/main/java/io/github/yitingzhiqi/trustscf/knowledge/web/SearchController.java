package io.github.yitingzhiqi.trustscf.knowledge.web;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.search.HybridSearchService;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchFilter;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchResult;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchUnavailableException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Hybrid search over the latest indexed version of every document (T205, ADR-0007). Read-only, so repeating a
 * request is harmless; results can change only when a document gets a new version.
 */
@Tag(name = "Search", description = "Hybrid retrieval")
@RestController
@RequestMapping("/api/knowledge")
class SearchController {

    private final HybridSearchService search;

    SearchController(HybridSearchService search) {
        this.search = search;
    }

    /**
     * @param topK results wanted; {@code null} means the configured default
     * @param docType only this type of document, or {@code null} for all
     * @param docIds only these documents, or {@code null}/empty for all
     * @param debug {@code true} to also get every route's candidates with ranks and scores (T209)
     */
    record SearchBody(@Schema(requiredMode = Schema.RequiredMode.REQUIRED) String query, Integer topK,
            DocumentType docType, List<String> docIds, Boolean debug) {
    }

    @Operation(summary = "Search the documents",
            description = "Read-only. BM25 and vector search over the latest versions, fused and reranked. `debug: "
                    + "true` adds the candidates of each route.")
    @ApiResponse(responseCode = "200", description = "The best chunks")
    @ApiResponse(responseCode = "400", description = "Empty query or topK out of range")
    @ApiResponse(responseCode = "503", description = "The keyword index cannot be reached; retry later")
    @PostMapping("/search")
    SearchResult search(@RequestBody SearchBody body) {
        try {
            SearchFilter filter = new SearchFilter(body.docType(), body.docIds());
            int topK = body.topK() != null ? body.topK() : search.properties().defaultTopK();
            return search.search(body.query(), topK, filter, Boolean.TRUE.equals(body.debug()));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_FAILED, e.getMessage());
        } catch (SearchUnavailableException e) {
            throw new BusinessException(KnowledgeErrorCode.SEARCH_UNAVAILABLE, e.getMessage(), e);
        }
    }
}
