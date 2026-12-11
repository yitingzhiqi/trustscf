package io.github.yitingzhiqi.trustscf.scf.web;

import io.github.yitingzhiqi.trustscf.scf.access.AccessPolicy;
import io.github.yitingzhiqi.trustscf.scf.access.Caller;
import static io.github.yitingzhiqi.trustscf.scf.web.OrderController.REQUEST_ID;

import io.github.yitingzhiqi.trustscf.scf.command.CommandExecutor.Result;
import io.github.yitingzhiqi.trustscf.scf.financing.DisbursementConfirmation;
import io.github.yitingzhiqi.trustscf.scf.financing.Financing;
import io.github.yitingzhiqi.trustscf.scf.financing.FinancingService;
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

@RestController
@RequestMapping("/api/scf")
class FinancingController {

    private static final String COLLECTION = "/receivables/{receivableId}/financings";
    private static final String FINANCING = COLLECTION + "/{id}";

    record ApplicationBody(
            @NotBlank @Size(max = 64) @Pattern(regexp = OrderController.PARTY_ID) String applicationRef,
            BigDecimal amount) {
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

    @PostMapping(COLLECTION)
    ResponseEntity<FinancingView> apply(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long receivableId, @Valid @RequestBody ApplicationBody body) {
        access.applyForFinancing(caller, receivableId);
        var result = financings.apply(requestId, receivableId, body.applicationRef(), body.amount());
        return respond(receivableId, result, result.replayed() ? HttpStatus.OK : HttpStatus.CREATED);
    }

    @GetMapping(FINANCING)
    FinancingView get(Caller caller, @PathVariable long receivableId, @PathVariable long id) {
        access.readReceivable(caller, receivableId);
        return view(receivableId, id);
    }

    private FinancingView view(long receivableId, long id) {
        return FinancingView.of(financings.find(receivableId, id));
    }

    @PostMapping(FINANCING + "/approval")
    ResponseEntity<FinancingView> approve(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long receivableId, @PathVariable long id) {
        access.decideFinancing(caller, receivableId);
        return respond(receivableId, financings.approve(requestId, receivableId, id), HttpStatus.OK);
    }

    @PostMapping(FINANCING + "/rejection")
    ResponseEntity<FinancingView> reject(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long receivableId, @PathVariable long id) {
        access.decideFinancing(caller, receivableId);
        return respond(receivableId, financings.reject(requestId, receivableId, id), HttpStatus.OK);
    }

    @PostMapping(FINANCING + "/disbursement-preparation")
    ResponseEntity<ConfirmationView> prepare(Caller caller, @RequestHeader(REQUEST_ID) String requestId,
            @PathVariable long receivableId, @PathVariable long id) {
        access.decideFinancing(caller, receivableId);
        var result = financings.prepareDisbursement(requestId, receivableId, id);
        return OrderController.respond(result, result.replayed() ? HttpStatus.OK : HttpStatus.CREATED,
                ConfirmationView.of(financings.findConfirmation(id, result.id())));
    }

    @PostMapping("/internal" + FINANCING + "/disbursement-confirmation")
    ResponseEntity<FinancingView> confirm(@RequestHeader(REQUEST_ID) String requestId,
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable long receivableId, @PathVariable long id, @Valid @RequestBody ConfirmationBody body) {
        return respond(receivableId, financings.confirmDisbursement(requestId, receivableId, id,
                body.confirmationId(), authorization), HttpStatus.OK);
    }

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
