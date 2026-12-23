package io.github.yitingzhiqi.trustscf.knowledge.web;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentIds;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentImportService;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.knowledge.index.Chunk;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexRepository;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexState;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexStatus;
import io.github.yitingzhiqi.trustscf.knowledge.index.VectorSide;
import io.github.yitingzhiqi.trustscf.knowledge.storage.StorageUnavailableException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Index state and chunks of a version (T204, ADR-0016). Both describe the index generation that answers
 * searches (ADR-0041): chunks are recomputed from the original in S3 with the settings that generation was built with.
 */
@Tag(name = "Index", description = "What retrieval sees of a version")
@RestController
@RequestMapping("/api/knowledge/documents")
class IndexController {

    private final DocumentImportService documents;
    private final IndexRepository index;
    private final IndexGenerations generations;

    IndexController(DocumentImportService documents, IndexRepository index, IndexGenerations generations) {
        this.documents = documents;
        this.index = index;
        this.generations = generations;
    }

    record IndexView(String docId, int version, IndexStatus status, int attempts, String error, Integer chunks,
            Instant indexedAt, VectorSide missingVectors) {

        static IndexView of(IndexState s) {
            return new IndexView(s.docId(), s.version(), s.status(), s.attempts(), s.error(), s.chunks(),
                    s.indexedAt(), s.missingVectors());
        }
    }

    record ChunkView(String chunkId, int seq, List<String> sectionPath, String text, int startOffset,
            int endOffset) {

        static ChunkView of(Chunk c) {
            return new ChunkView(c.chunkId(), c.seq(), c.sectionPath(), c.text(), c.startOffset(), c.endOffset());
        }
    }

    @Operation(summary = "Get the index state of a version",
            description = "`missingVectors` names the vector collection (`PRIMARY` or `BACKUP`) an `INDEXED` version is "
                    + "still missing in because that embedding model failed; it is added in the background.")
    @ApiResponse(responseCode = "200", description = "The state")
    @ApiResponse(responseCode = "404", description = "No such document or version")
    @GetMapping("/{docId}/versions/{version}/index")
    IndexView state(@PathVariable String docId, @PathVariable int version) {
        requireDocId(docId);
        return IndexView.of(index.find(generations.active().id(), docId, version)
                .orElseThrow(() -> new BusinessException(KnowledgeErrorCode.VERSION_NOT_FOUND)));
    }

    @Operation(summary = "List the chunks of a version")
    @ApiResponse(responseCode = "200", description = "The chunks, in document order")
    @ApiResponse(responseCode = "404", description = "No such document or version")
    @ApiResponse(responseCode = "503", description = "The object store cannot be reached; retry later")
    @GetMapping("/{docId}/versions/{version}/chunks")
    List<ChunkView> chunks(@PathVariable String docId, @PathVariable int version) {
        requireDocId(docId);
        DocumentVersion v = documents.version(docId, version);
        byte[] original;
        try {
            original = documents.content(v);
        } catch (StorageUnavailableException e) {
            throw new BusinessException(KnowledgeErrorCode.STORAGE_UNAVAILABLE, e.getMessage(), e);
        }
        return generations.active().spec().chunker()
                .chunk(docId, version, new String(original, StandardCharsets.UTF_8)).stream()
                .map(ChunkView::of).toList();
    }

    private static void requireDocId(String docId) {
        if (!DocumentIds.isValid(docId)) {
            throw new BusinessException(CommonErrorCode.VALIDATION_FAILED,
                    "docId must match " + DocumentIds.DOC_ID.pattern());
        }
    }
}
