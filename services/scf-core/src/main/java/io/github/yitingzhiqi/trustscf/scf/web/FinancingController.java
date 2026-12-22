package io.github.yitingzhiqi.trustscf.scf.web;

import io.github.yitingzhiqi.trustscf.scf.access.AccessPolicy;
import io.github.yitingzhiqi.trustscf.scf.access.Caller;
import static io.github.yitingzhiqi.trustscf.scf.web.OrderController.REQUEST_ID;

import io.github.yitingzhiqi.trustscf.scf.command.CommandExecutor.Result;
import io.github.yitingzhiqi.trustscf.scf.financing.DisbursementConfirmation;
import io.github.yitingzhiqi.trustscf.scf.financing.Financing;
import io.github.yitingzhiqi.trustscf.scf.financing.FinancingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Financings", description = "Financing against a receivable, from application to settlement")
@RestController
@RequestMapping("/api/scf")
class FinancingController {

    private static final String COLLECTION = "/receivables/{receivableId}/financings";
    private static final String FINANCING = COLLECTION + "/{id}";

    record ApplicationBody(
            @Schema(example = "APP-0001")
            @NotBlank @Size(max = 64) @Pattern(regexp = OrderController.PARTY_ID) String applicationRef,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal amount) {
    }

    record ConfirmationBody(@NotNull @Positive Long confirmationId) {
    }

    record FinancingView(String id, String financingNo, String receivableId, String applicationRef, BigDecimal amount,
            Financing.Status status, Instant createdAt, Instant updatedAt) {

        static FinancingView of(Financing financing) {
            return new FinancingView(String.valueOf(financing.id()), Financing.numberFor(financing.id()),
                    String.valueOf(financing.receivableId()), financing.applicationRef(), financing.amount(),
                    financing.status(), financing.createdAt(), financing.updatedAt());
        }
    }

    record ConfirmationView(String id, String financingId, Instant expiresAt) {

        static ConfirmationView of(DisbursementConfirmation confirmation) {
            return new ConfirmationView(String.valueOf(confirmation.id()), String.valueOf(confirmation.financingId()),
                    confirmation.expiresAt());
        }
    }

    private final FinancingService financings;
    private final AccessPolicy access;

    FinancingController(FinancingService financings, AccessPolicy access) {
        this.financings = financings;
        this.access = access;
    }

    @Operation(summary = "Apply for financing",
            description = "Only the creditor (the SUPPLIER). The sum of open financings cannot exceed the "
                    + "receivable.")
    @ApiResponse(responseCode = "201", description = "Application stored")
    @ApiResponse(responseCode = "200", description = "A repeat of an earlier request: the stored result")
    @ApiResponse(responseCode = "400", description = "The amount is invalid")
    @ApiResponse(responseCode = "403", description = "The caller may not do this on this record")
    @ApiResponse(responseCode = "404", description = "No such receivable")
    @ApiResponse(responseCode = "409",
            description = "Not enough credit left on the receivable, application reference already used, or wrong "
                    + "state")
    @PostMapping(COLLECTION)
    ResponseEntity<FinancingView> apply(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long receivableId, @Valid @RequestBody ApplicationBody body) {
        access.applyForFinancing(caller, receivableId);
        var result = financings.apply(requestId, receivableId, body.applicationRef(), body.amount());
        return respond(receivableId, result, result.replayed() ? HttpStatus.OK : HttpStatus.CREATED);
    }

    @Operation(summary = "Get a financing", description = "The two parties, FUNDER and RISK_AGENT.")
    @ApiResponse(responseCode = "200", description = "The financing")
    @ApiResponse(responseCode = "403", description = "The caller may not do this on this record")
    @ApiResponse(responseCode = "404", description = "No such receivable or financing")
    @GetMapping(FINANCING)
    FinancingView get(Caller caller, @PathVariable long receivableId, @PathVariable long id) {
        access.readReceivable(caller, receivableId);
        return view(receivableId, id);
    }

    private FinancingView view(long receivableId, long id) {
        return FinancingView.of(financings.find(receivableId, id));
    }

    @Operation(summary = "Approve a financing", description = "FUNDER only.")
    @ApiResponse(responseCode = "200", description = "Financing approved")
    @ApiResponse(responseCode = "403", description = "The caller may not do this on this record")
    @ApiResponse(responseCode = "404", description = "No such receivable or financing")
    @ApiResponse(responseCode = "409",
            description = "Not allowed in the current state, changed by someone else meanwhile, or the key was used "
                    + "for a different request")
    @PostMapping(FINANCING + "/approval")
    ResponseEntity<FinancingView> approve(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long receivableId, @PathVariable long id) {
        access.decideFinancing(caller, receivableId);
        return respond(receivableId, financings.approve(requestId, receivableId, id), HttpStatus.OK);
    }

    @Operation(summary = "Reject a financing", description = "FUNDER only.")
    @ApiResponse(responseCode = "200", description = "Financing rejected")
    @ApiResponse(responseCode = "403", description = "The caller may not do this on this record")
    @ApiResponse(responseCode = "404", description = "No such receivable or financing")
    @ApiResponse(responseCode = "409",
            description = "Not allowed in the current state, changed by someone else meanwhile, or the key was used "
                    + "for a different request")
    @PostMapping(FINANCING + "/rejection")
    ResponseEntity<FinancingView> reject(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long receivableId, @PathVariable long id) {
        access.decideFinancing(caller, receivableId);
        return respond(receivableId, financings.reject(requestId, receivableId, id), HttpStatus.OK);
    }

    @Operation(summary = "Prepare the disbursement",
            description = "FUNDER only. Moves no money: it returns a confirmation id with an expiry, and an operator "
                    + "must confirm it on an internal endpoint.")
    @ApiResponse(responseCode = "201", description = "Confirmation created")
    @ApiResponse(responseCode = "200", description = "A repeat of an earlier request: the stored result")
    @ApiResponse(responseCode = "403", description = "The caller may not do this on this record")
    @ApiResponse(responseCode = "404", description = "No such receivable or financing")
    @ApiResponse(responseCode = "409",
            description = "Not allowed in the current state, changed by someone else meanwhile, or the key was used "
                    + "for a different request")
    @PostMapping(FINANCING + "/disbursement-preparation")
    ResponseEntity<ConfirmationView> prepare(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long receivableId, @PathVariable long id) {
        access.decideFinancing(caller, receivableId);
        var result = financings.prepareDisbursement(requestId, receivableId, id);
        return OrderController.respond(result, result.replayed() ? HttpStatus.OK : HttpStatus.CREATED,
                ConfirmationView.of(financings.findConfirmation(id, result.id())));
    }

    @Operation(summary = "Release the funds (operator)",
            description = "Operator token required; not reachable from outside.")
    @PostMapping("/internal" + FINANCING + "/disbursement-confirmation")
    ResponseEntity<FinancingView> confirm(@RequestHeader(REQUEST_ID) String requestId,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable long receivableId, @PathVariable long id, @Valid @RequestBody ConfirmationBody body) {
        return respond(receivableId, financings.confirmDisbursement(requestId, receivableId, id,
                body.confirmationId(), authorization), HttpStatus.OK);
    }

    @Operation(summary = "Settle a financing", description = "FUNDER only.")
    @ApiResponse(responseCode = "200", description = "Financing settled")
    @ApiResponse(responseCode = "403", description = "The caller may not do this on this record")
    @ApiResponse(responseCode = "404", description = "No such receivable or financing")
    @ApiResponse(responseCode = "409",
            description = "Not allowed in the current state, changed by someone else meanwhile, or the key was used "
                    + "for a different request")
    @PostMapping(FINANCING + "/settlement")
    ResponseEntity<FinancingView> settle(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long receivableId, @PathVariable long id) {
        access.decideFinancing(caller, receivableId);
        return respond(receivableId, financings.settle(requestId, receivableId, id), HttpStatus.OK);
    }

    private ResponseEntity<FinancingView> respond(long receivableId, Result result, HttpStatus status) {
        return OrderController.respond(result, status, view(receivableId, result.id()));
    }
}
