package io.github.yitingzhiqi.trustscf.scf.web;

import io.github.yitingzhiqi.trustscf.scf.access.AccessPolicy;
import io.github.yitingzhiqi.trustscf.scf.access.Caller;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableService;
import io.github.yitingzhiqi.trustscf.scf.web.ScfViews.ReceivableView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Receivable state changes. Same request id rules as {@link OrderController}. */
@Tag(name = "Receivables", description = "Confirmation by the debtor, withdrawal by the creditor")
@RestController
@RequestMapping("/api/scf/receivables")
class ReceivableController {

    private final ReceivableService receivables;
    private final AccessPolicy access;

    ReceivableController(ReceivableService receivables, AccessPolicy access) {
        this.receivables = receivables;
        this.access = access;
    }

    @Operation(summary = "Get a receivable", description = "The two parties, FUNDER and RISK_AGENT.")
    @ApiResponse(responseCode = "200", description = "The receivable")
    @ApiResponse(responseCode = "403", description = "The caller may not do this on this record")
    @ApiResponse(responseCode = "404", description = "No such receivable")
    @GetMapping("/{id}")
    ReceivableView get(Caller caller, @PathVariable long id) {
        access.readReceivable(caller, id);
        return ReceivableView.of(receivables.find(id));
    }

    /** The debtor confirms the receivable (确权). */
    @Operation(summary = "Confirm a receivable",
            description = "Only the debtor (the BUYER of the order) can acknowledge the debt.")
    @ApiResponse(responseCode = "200", description = "Receivable confirmed")
    @ApiResponse(responseCode = "403", description = "The caller may not do this on this record")
    @ApiResponse(responseCode = "404", description = "No such receivable")
    @ApiResponse(responseCode = "409",
            description = "Not allowed in the current state, changed by someone else meanwhile, or the key was used "
                    + "for a different request")
    @PostMapping("/{id}/confirmation")
    ResponseEntity<ReceivableView> confirm(Caller caller, @RequestHeader(OrderController.REQUEST_ID) String requestId,
            @PathVariable long id) {
        access.confirmReceivable(caller, id);
        var result = receivables.confirm(requestId, id);
        return OrderController.respond(result, HttpStatus.OK, ReceivableView.of(receivables.find(result.id())));
    }

    @Operation(summary = "Withdraw a receivable", description = "Only the creditor (the SUPPLIER).")
    @ApiResponse(responseCode = "200", description = "Receivable cancelled")
    @ApiResponse(responseCode = "403", description = "The caller may not do this on this record")
    @ApiResponse(responseCode = "404", description = "No such receivable")
    @ApiResponse(responseCode = "409",
            description = "Not allowed in the current state, changed by someone else meanwhile, or the key was used "
                    + "for a different request")
    @PostMapping("/{id}/cancellation")
    ResponseEntity<ReceivableView> cancel(Caller caller, @RequestHeader(OrderController.REQUEST_ID) String requestId,
            @PathVariable long id) {
        access.cancelReceivable(caller, id);
        var result = receivables.cancel(requestId, id);
        return OrderController.respond(result, HttpStatus.OK, ReceivableView.of(receivables.find(result.id())));
    }
}
