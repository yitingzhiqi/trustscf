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

    @PostMapping("/anchors")
    ResponseEntity<MessageView> anchor(@Valid @RequestBody AnchorBody body) {
        var request = parse(() -> new AnchorRequest(BusinessKey.of(body.businessKey()), Digest.ofHex(body.hash())));
        var accepted = commands.anchor(request);
        return respond(accepted.message(), accepted.duplicate());
    }

    @PostMapping("/state-changes")
    ResponseEntity<MessageView> recordStateChange(@Valid @RequestBody StateChangeBody body) {
        var request = parse(() -> new StateChangeRequest(BusinessKey.of(body.businessKey()),
                RequestId.of(body.requestId()), body.from(), body.to()));
        var accepted = commands.recordStateChange(request);
        return respond(accepted.message(), accepted.duplicate());
    }

    @GetMapping("/anchors/{businessKey}/verification")
    VerifyView verify(@PathVariable String businessKey, @RequestParam String hash) {
        BusinessKey key = parse(() -> BusinessKey.of(businessKey));
        Digest digest = parse(() -> Digest.ofHex(hash));
        return onChain(() -> VerifyView.of(ledger.verifyHash(key, digest)));
    }

    @GetMapping("/history/{businessKey}")
    List<EventView> history(@PathVariable String businessKey) {
        BusinessKey key = parse(() -> BusinessKey.of(businessKey));
        return onChain(() -> ledger.queryHistory(key).stream().map(EventView::of).toList());
    }

    @GetMapping(INTERNAL + "/messages/{id}")
    MessageView message(@PathVariable long id) {
        return MessageView.of(commands.find(id), null);
    }

    /** Operator view, typically {@code ?status=DEAD}. */
    @GetMapping(INTERNAL + "/messages")
    List<MessageView> messages(@RequestParam LedgerMessage.Status status,
            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
        return commands.findByStatus(status, limit).stream().map(m -> MessageView.of(m, null)).toList();
    }

    /** Operator action: retry a dead-lettered message with a fresh attempt budget. */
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
