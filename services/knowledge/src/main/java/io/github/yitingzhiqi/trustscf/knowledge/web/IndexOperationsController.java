package io.github.yitingzhiqi.trustscf.knowledge.web;

import io.github.yitingzhiqi.trustscf.knowledge.index.GenerationStatus;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGeneration;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations.Progress;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations.Rebuild;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexSpec;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexStatus;
import io.github.yitingzhiqi.trustscf.knowledge.index.VectorSide;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Rebuild the index with the current rules and settings, switch searches to it, and back (T617, ADR-0041). The
 * work itself runs in the background indexer; {@code tools/knowledge-index/index.sh} drives these endpoints.
 */
@Tag(name = "Index operations", description = "OPERATOR only: rebuild, switch and roll back the search index")
@RestController
@RequestMapping("/api/knowledge/ops/index")
class IndexOperationsController {

    /** Documents listed per generation; {@code behindCount} has the full number. */
    private static final int MAX_LISTED = 20;

    private final IndexGenerations generations;

    IndexOperationsController(IndexGenerations generations) {
        this.generations = generations;
    }

    record GenerationView(int generation, GenerationStatus status, IndexSpec spec, String vectorCollection,
            String backupVectorCollection, String keywordIndex, String createdBy, Instant createdAt, String activatedBy, Instant activatedAt,
            String droppedBy, Instant dropRequestedAt, Instant droppedAt) {

        static GenerationView of(IndexGeneration g) {
            return new GenerationView(g.id(), g.status(), g.spec(), g.vectorCollection(),
                    g.backupVectorCollection(), g.keywordIndex(),
                    g.createdBy(), g.createdAt(), g.activatedBy(), g.activatedAt(), g.droppedBy(), g.dropRequestedAt(),
                    g.droppedAt());
        }
    }

    /** {@code versions} is empty for a dropped generation. */
    record ProgressView(GenerationView index, boolean matchesConfiguration, Map<IndexStatus, Integer> versions,
            Map<VectorSide, Integer> missingVectors, int behindCount, List<String> behind) {

        static ProgressView of(Progress p) {
            return new ProgressView(GenerationView.of(p.generation()), p.matchesConfiguration(), p.counts(),
                    p.missingVectors(),
                    p.behind().size(), p.behind().stream().limit(MAX_LISTED).toList());
        }
    }

    record IndexesView(IndexSpec configured, boolean upToDate, List<ProgressView> generations) {
    }

    record RebuildView(Rebuild.Outcome outcome, GenerationView index) {
    }

    @Operation(summary = "List the index generations and their progress",
            description = "OPERATOR only. `upToDate` is false while searches use an index built with other rules or "
                    + "settings than the service has now. `behind` lists documents a generation still lacks in the "
                    + "version that searches find now, or without the vectors of one collection (`missingVectors` "
                    + "counts those); it can be activated once that is empty.")
    @ApiResponse(responseCode = "200", description = "Every generation ever built, oldest first")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @GetMapping
    IndexesView list(Operator operator) {
        List<Progress> all = generations.progress();
        boolean upToDate = all.stream().anyMatch(p -> p.generation().status() == GenerationStatus.ACTIVE
                && p.matchesConfiguration());
        return new IndexesView(generations.configured(), upToDate, all.stream().map(ProgressView::of).toList());
    }

    @Operation(summary = "Rebuild the index with the current rules and settings",
            description = "OPERATOR only. Builds a new index next to the running one, in the background; searches do "
                    + "not change until it is activated. Every document is embedded again, which costs model tokens. "
                    + "Calling it again returns the same rebuild and retries the versions that failed.")
    @ApiResponse(responseCode = "200", description = "STARTED, RESUMED, or UP_TO_DATE when nothing has to be done")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "409", description = "A standby index with other settings exists; drop it first")
    @PostMapping("/rebuild")
    RebuildView rebuild(Operator operator) {
        Rebuild rebuild = generations.rebuild(operator.id());
        return new RebuildView(rebuild.outcome(), GenerationView.of(rebuild.generation()));
    }

    @Operation(summary = "Switch searches to a generation",
            description = "OPERATOR only. Also the rollback: the previous index stays as standby and keeps receiving "
                    + "new documents until it is dropped.")
    @ApiResponse(responseCode = "200", description = "The generation, now ACTIVE")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "No such generation")
    @ApiResponse(responseCode = "409", description = "It lacks documents that searches find now, or was dropped")
    @PostMapping("/generations/{generation}/activate")
    GenerationView activate(Operator operator, @PathVariable int generation) {
        return GenerationView.of(generations.activate(generation, operator.id()));
    }

    @Operation(summary = "Drop a standby generation",
            description = "OPERATOR only. Deletes its Milvus collection and Elasticsearch index in the background, "
                    + "after the searches still using it are over; it can no longer be rolled back to.")
    @ApiResponse(responseCode = "200", description = "The generation, DROPPING or already DROPPED")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "No such generation")
    @ApiResponse(responseCode = "409", description = "It answers searches; switch to another one first")
    @DeleteMapping("/generations/{generation}")
    GenerationView drop(Operator operator, @PathVariable int generation) {
        return GenerationView.of(generations.drop(generation, operator.id()));
    }
}
