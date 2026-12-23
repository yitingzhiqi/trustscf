package io.github.yitingzhiqi.trustscf.reconcile.web;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.arbitration.ArbitrationService;
import io.github.yitingzhiqi.trustscf.reconcile.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.reconcile.document.DocumentService;
import io.github.yitingzhiqi.trustscf.reconcile.run.ReconcileService;
import io.github.yitingzhiqi.trustscf.reconcile.web.ReconcileDtos.ArbitrationView;
import io.github.yitingzhiqi.trustscf.reconcile.web.ReconcileDtos.DocumentView;
import io.github.yitingzhiqi.trustscf.reconcile.web.ReconcileDtos.RunView;
import io.github.yitingzhiqi.trustscf.reconcile.web.ReconcileDtos.SubmitBody;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reconciliation API (T107). Every write is idempotent without an Idempotency-Key header, because
 * the natural keys already identify the request: a document version by (batch, type, number,
 * canonical hash), a run by (batch, fingerprint of its input). See ADR-0013.
 */
@Tag(name = "Reconciliation", description = "Documents, runs and arbitration")
@RestController
@RequestMapping("/api/reconcile")
class ReconcileController {

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,39}");

    private final DocumentService submissions;
    private final DocumentRepository documents;
    private final ReconcileService reconcile;
    private final ArbitrationService arbitration;

    ReconcileController(DocumentService submissions, DocumentRepository documents, ReconcileService reconcile,
            ArbitrationService arbitration) {
        this.submissions = submissions;
        this.documents = documents;
        this.reconcile = reconcile;
        this.arbitration = arbitration;
    }

    /** Stores documents from their source parties. 201 when at least one new version was stored, else 200. */
    @Operation(summary = "Submit documents of a batch",
            description = "Changing a document stores a new version next to the old one.")
    @ApiResponse(responseCode = "201", description = "At least one new version was stored")
    @ApiResponse(responseCode = "200", description = "Every version was already stored")
    @ApiResponse(responseCode = "400", description = "A document is invalid")
    @PostMapping("/batches/{batchNo}/documents")
    ResponseEntity<List<DocumentView>> submit(@PathVariable String batchNo, @Valid @RequestBody SubmitBody body) {
        List<ReconDocument> parsed = parse(() -> body.documents().stream().map(d -> d.toDocument(batchNo)).toList());
        var stored = submissions.submit(parsed);
        boolean anyCreated = stored.stream().anyMatch(DocumentService.Submitted::created);
        return ResponseEntity.status(anyCreated ? HttpStatus.CREATED : HttpStatus.OK)
                .body(stored.stream().map(s -> DocumentView.of(s.document(), s.created())).toList());
    }

    @Operation(summary = "List the stored documents of a batch")
    @ApiResponse(responseCode = "200", description = "All versions")
    @ApiResponse(responseCode = "400", description = "Malformed batch number")
    @GetMapping("/batches/{batchNo}/documents")
    List<DocumentView> list(@PathVariable String batchNo) {
        return documents.findByBatch(id(batchNo)).stream().map(s -> DocumentView.of(s, null)).toList();
    }

    /** Reconciles the batch. 201 with a new run, or 200 with the stored run when the input is unchanged. */
    @Operation(summary = "Reconcile a batch")
    @ApiResponse(responseCode = "201", description = "A new run")
    @ApiResponse(responseCode = "200", description = "The documents have not changed since an earlier run: that run")
    @ApiResponse(responseCode = "404", description = "No documents for this batch")
    @PostMapping("/batches/{batchNo}/runs")
    ResponseEntity<RunView> run(@PathVariable String batchNo) {
        var outcome = reconcile.run(id(batchNo));
        return ResponseEntity.status(outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(RunView.of(outcome.run(), outcome.replayed()));
    }

    @Operation(summary = "Get the latest run of a batch")
    @ApiResponse(responseCode = "200", description = "The run with its discrepancies")
    @ApiResponse(responseCode = "404", description = "This batch was never reconciled")
    @GetMapping("/batches/{batchNo}/runs/latest")
    RunView latest(@PathVariable String batchNo) {
        return RunView.of(reconcile.latest(id(batchNo)), null);
    }

    @Operation(summary = "Get a run")
    @ApiResponse(responseCode = "200", description = "The run with its discrepancies")
    @ApiResponse(responseCode = "404", description = "No such run")
    @GetMapping("/runs/{runId}")
    RunView find(@PathVariable long runId) {
        return RunView.of(reconcile.find(runId), null);
    }

    /** Checks every document of one finding against the chain. Read-only. */
    @Operation(summary = "Check the documents of a discrepancy against the chain",
            description = "Read-only. Shows which side still holds the anchored original.")
    @ApiResponse(responseCode = "200", description = "The verdict per document")
    @ApiResponse(responseCode = "404", description = "No such discrepancy")
    @ApiResponse(responseCode = "503", description = "The ledger could not be asked; retry later")
    @GetMapping("/discrepancies/{discrepancyId}/arbitration")
    ArbitrationView arbitrateDiscrepancy(@PathVariable long discrepancyId) {
        return ArbitrationView.of(arbitration.forDiscrepancy(discrepancyId));
    }

    /** Checks every stored version of one document number against the chain. Read-only. */
    @Operation(summary = "Check all versions of one document against the chain", description = "Read-only.")
    @ApiResponse(responseCode = "200", description = "The verdict per version")
    @ApiResponse(responseCode = "404", description = "No such document")
    @ApiResponse(responseCode = "503", description = "The ledger could not be asked; retry later")
    @GetMapping("/batches/{batchNo}/documents/{docType}/{docNo}/arbitration")
    ArbitrationView arbitrateDocument(@PathVariable String batchNo, @PathVariable DocumentType docType,
            @PathVariable String docNo) {
        return ArbitrationView.of(arbitration.forDocument(id(batchNo), docType, id(docNo)));
    }

    private static String id(String value) {
        if (!ID.matcher(value).matches()) {
            throw new BusinessException(CommonErrorCode.VALIDATION_FAILED,
                    "Identifiers must match [A-Za-z0-9][A-Za-z0-9._-]* and be at most 40 characters");
        }
        return value;
    }

    /** Document rules the bean annotations cannot express (see ReconDocument). */
    private static <T> T parse(Supplier<T> parser) {
        try {
            return parser.get();
        } catch (IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_FAILED, e.getMessage());
        }
    }
}
