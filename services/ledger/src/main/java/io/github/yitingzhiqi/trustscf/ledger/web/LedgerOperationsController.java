package io.github.yitingzhiqi.trustscf.ledger.web;

import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage.Status;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessageOperations;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessageOperations.Detail;
import io.github.yitingzhiqi.trustscf.ledger.outbox.MessageOperationLog.Action;
import io.github.yitingzhiqi.trustscf.ledger.web.LedgerDtos.MessageView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Failed and dead-lettered messages: list, replay, discard (T615, ADR-0039). Unlike
 * {@code /api/ledger/internal/**} these go through gateway-edge, because every action needs a named
 * operator; the {@link Operator} parameter refuses everyone else.
 */
@Tag(name = "Failed messages", description = "OPERATOR only: messages the ledger gave up on")
@RestController
@RequestMapping("/api/ledger/ops/messages")
class LedgerOperationsController {

    record DiscardBody(
            @Schema(example = "Duplicate of a message that was entered by hand")
            @NotBlank @Size(max = 200) String reason) {
    }

    record ActionView(Action action, String operatorId, String reason, Status fromStatus, String fromErrorCode,
            Instant createdAt) {
    }

    record MessageDetailView(MessageView message, String lastError, List<ActionView> actions) {

        static MessageDetailView of(Detail detail) {
            return new MessageDetailView(MessageView.of(detail.message(), null), detail.message().lastError(),
                    detail.actions().stream().map(a -> new ActionView(a.action(), a.operatorId(), a.reason(),
                            a.fromStatus(), a.fromErrorCode(), a.createdAt())).toList());
        }
    }

    private final LedgerMessageOperations operations;

    LedgerOperationsController(LedgerMessageOperations operations) {
        this.operations = operations;
    }

    @Operation(summary = "List failed messages",
            description = "OPERATOR only. Oldest first; pass the last id of a page as `afterId` to get the next one.")
    @ApiResponse(responseCode = "200", description = "One page; empty when nothing needs attention")
    @ApiResponse(responseCode = "400", description = "Unknown status or limit out of range")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @GetMapping
    List<MessageView> list(Operator operator, @RequestParam(defaultValue = "FAILED,DEAD") @NotEmpty Set<Status> status,
            @RequestParam(defaultValue = "0") @Min(0) long afterId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
        return operations.list(status, afterId, limit).stream().map(m -> MessageView.of(m, null)).toList();
    }

    @Operation(summary = "Get a message with its operator actions", description = "OPERATOR only.")
    @ApiResponse(responseCode = "200", description = "The message, its last error and who did what to it")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "No such message")
    @GetMapping("/{id}")
    MessageDetailView get(Operator operator, @PathVariable long id) {
        return MessageDetailView.of(operations.find(id));
    }

    @Operation(summary = "Replay a failed message",
            description = "OPERATOR only. "
                    + "Sends it again with a fresh attempt budget and its original idempotency key. DEAD messages "
                    + "always; FAILED ones only after a state mismatch, and only while no later state change of the "
                    + "same key was sent or is waiting. A message already waiting is left alone.")
    @ApiResponse(responseCode = "200", description = "The message as it stands now")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "No such message")
    @ApiResponse(responseCode = "409", description = "Already on chain, discarded, or a replay cannot succeed")
    @PostMapping("/{id}/replay")
    MessageDetailView replay(Operator operator, @PathVariable long id) {
        return MessageDetailView.of(operations.replay(id, operator.id()));
    }

    @Operation(summary = "Discard a failed message",
            description = "OPERATOR only, with a reason. "
                    + "Final: it is never sent, and later state changes of the same key no longer wait for it. "
                    + "Discarding it again changes nothing.")
    @ApiResponse(responseCode = "200", description = "The discarded message")
    @ApiResponse(responseCode = "400", description = "No reason given")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "No such message")
    @ApiResponse(responseCode = "409", description = "Waiting or already on chain")
    @PostMapping("/{id}/discard")
    MessageDetailView discard(Operator operator, @PathVariable long id, @Valid @RequestBody DiscardBody body) {
        return MessageDetailView.of(operations.discard(id, operator.id(), body.reason()));
    }
}
