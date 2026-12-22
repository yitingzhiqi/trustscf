package io.github.yitingzhiqi.trustscf.ledger.web;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.ledger.LedgerErrorCode;
import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerService;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.RequestId;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerCommandService;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage;
import io.github.yitingzhiqi.trustscf.ledger.web.LedgerDtos.AnchorBody;
import io.github.yitingzhiqi.trustscf.ledger.web.LedgerDtos.EventView;
import io.github.yitingzhiqi.trustscf.ledger.web.LedgerDtos.MessageView;
import io.github.yitingzhiqi.trustscf.ledger.web.LedgerDtos.StateChangeBody;
import io.github.yitingzhiqi.trustscf.ledger.web.LedgerDtos.VerifyView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP face of LedgerService (ADR-0002). Writes are accepted into the local message table:
 * 200 with the receipt when the chain answered at once, 202 when it will be sent later.
 * Reads go to the chain directly; they answer 503 while it is down.
 *
 * <p>Message status, dead-letter listing and replay are operator and service-to-service endpoints
 * under {@code /api/ledger/internal/}: gateway-edge denies {@code /api/*\/internal/**} to every
 * external caller (ADR-0010), so they are reachable only inside the network (or through an SSH
 * tunnel to dev-aws), never by an authenticated API client.
 */
@Tag(name = "Ledger", description = "Anchor, verify, history")
@RestController
@RequestMapping("/api/ledger")
class LedgerController {

    static final String INTERNAL = "/internal";

    private final LedgerCommandService commands;
    private final LedgerService ledger;

    LedgerController(LedgerCommandService commands, LedgerService ledger) {
        this.commands = commands;
        this.ledger = ledger;
    }

    @Operation(summary = "Anchor a hash",
            description = "Idempotent by business key and hash: anchoring the same pair again changes nothing.")
    @ApiResponse(responseCode = "200", description = "On chain")
    @ApiResponse(responseCode = "202", description = "Stored; it will be sent when the chain is reachable")
    @ApiResponse(responseCode = "400", description = "Malformed key or hash")
    @ApiResponse(responseCode = "409", description = "A different hash is already anchored under this key")
    @PostMapping("/anchors")
    ResponseEntity<MessageView> anchor(@Valid @RequestBody AnchorBody body) {
        var request = parse(() -> new AnchorRequest(BusinessKey.of(body.businessKey()), Digest.ofHex(body.hash())));
        var accepted = commands.anchor(request);
        return respond(accepted.message(), accepted.duplicate());
    }

    @Operation(summary = "Record a receivable state change",
            description = "Idempotent by business key and request id.")
    @ApiResponse(responseCode = "200", description = "On chain")
    @ApiResponse(responseCode = "202", description = "Stored; it will be sent when the chain is reachable")
    @ApiResponse(responseCode = "400", description = "Malformed request")
    @ApiResponse(responseCode = "409",
            description = "The state on chain is not `from`, or the request id was used for a different change")
    @ApiResponse(responseCode = "422", description = "Not a step of the receivable state machine")
    @PostMapping("/state-changes")
    ResponseEntity<MessageView> recordStateChange(@Valid @RequestBody StateChangeBody body) {
        var request = parse(() -> new StateChangeRequest(BusinessKey.of(body.businessKey()),
                RequestId.of(body.requestId()), body.from(), body.to()));
        var accepted = commands.recordStateChange(request);
        return respond(accepted.message(), accepted.duplicate());
    }

    @Operation(summary = "Compare a hash with the chain",
            description = "A mismatch is a normal answer (200), not an error.")
    @ApiResponse(responseCode = "200", description = "The comparison")
    @ApiResponse(responseCode = "400", description = "Malformed key or hash")
    @ApiResponse(responseCode = "503", description = "The chain cannot be reached; retry later")
    @GetMapping("/anchors/{businessKey}/verification")
    VerifyView verify(@PathVariable String businessKey, @RequestParam String hash) {
        BusinessKey key = parse(() -> BusinessKey.of(businessKey));
        Digest digest = parse(() -> Digest.ofHex(hash));
        return onChain(() -> VerifyView.of(ledger.verifyHash(key, digest)));
    }

    @Operation(summary = "List the chain events of a business key")
    @ApiResponse(responseCode = "200", description = "Events in chain order; empty when there are none")
    @ApiResponse(responseCode = "400", description = "Malformed key")
    @ApiResponse(responseCode = "503", description = "The chain cannot be reached; retry later")
    @GetMapping("/history/{businessKey}")
    List<EventView> history(@PathVariable String businessKey) {
        BusinessKey key = parse(() -> BusinessKey.of(businessKey));
        return onChain(() -> ledger.queryHistory(key).stream().map(EventView::of).toList());
    }

    @Operation(summary = "Get a stored message (operator)")
    @GetMapping(INTERNAL + "/messages/{id}")
    MessageView message(@PathVariable long id) {
        return MessageView.of(commands.find(id), null);
    }

    /** Operator view, typically {@code ?status=DEAD}. */
    @Operation(summary = "List stored messages by status (operator)")
    @GetMapping(INTERNAL + "/messages")
    List<MessageView> messages(@RequestParam LedgerMessage.Status status,
            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
        return commands.findByStatus(status, limit).stream().map(m -> MessageView.of(m, null)).toList();
    }

    /** Operator action: retry a dead-lettered message with a fresh attempt budget. */
    @Operation(summary = "Retry a dead message (operator)")
    @PostMapping(INTERNAL + "/messages/{id}/replay")
    ResponseEntity<MessageView> replay(@PathVariable long id) {
        return respond(commands.replay(id), null);
    }

    private static ResponseEntity<MessageView> respond(LedgerMessage message, Boolean duplicate) {
        HttpStatus status = message.status() == LedgerMessage.Status.SUCCEEDED ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(MessageView.of(message, duplicate));
    }

    /** Value-type checks the bean annotations cannot express (for example an all-zero hash). */
    private static <T> T parse(Supplier<T> parser) {
        try {
            return parser.get();
        } catch (IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.VALIDATION_FAILED, e.getMessage());
        }
    }

    private static <T> T onChain(Supplier<T> read) {
        try {
            return read.get();
        } catch (LedgerUnavailableException e) {
            throw new BusinessException(LedgerErrorCode.CHAIN_UNAVAILABLE);
        }
    }
}
