package io.github.yitingzhiqi.trustscf.scf.web;

import io.github.yitingzhiqi.trustscf.scf.access.AccessPolicy;
import io.github.yitingzhiqi.trustscf.scf.access.Caller;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.DeliveryType;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxMessage.Status;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxOperationLog.Action;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxOperations;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxOperations.Detail;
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

/** Outbox rows the ledger refused: list, replay, discard (T615, ADR-0039). */
@Tag(name = "Failed messages", description = "OPERATOR only: outbox messages the ledger refused")
@RestController
@RequestMapping("/api/scf/ops/outbox")
class OutboxOperationsController {

    record DiscardBody(
            @Schema(example = "Duplicate of a message that was entered by hand")
            @NotBlank @Size(max = 200) String reason) {
    }

    record ActionView(Action action, String operatorId, String reason, Status fromStatus, String fromErrorCode,
            Instant createdAt) {
    }

    record OutboxMessageView(
            String id,
            String businessKey,
            DeliveryType type,
            String from,
            String to,
            String hash,
            Status status,
            int attempts,
            Instant nextAttemptAt,
            String lastErrorCode,
            Long ledgerMessageId,
            Instant createdAt) {

        static OutboxMessageView of(OutboxMessage m) {
            return new OutboxMessageView(String.valueOf(m.id()), m.businessKey(), m.deliveryType(),
                    m.fromState() == null ? null : m.fromState().name(),
                    m.toState() == null ? null : m.toState().name(),
                    m.anchorHash() == null ? null : m.anchorHash().toHex(), m.status(), m.attempts(),
                    m.status() == Status.PENDING ? m.nextAttemptAt() : null, m.lastErrorCode(), m.ledgerMessageId(),
                    m.createdAt());
        }
    }

    record MessageDetailView(OutboxMessageView message, String lastError, List<ActionView> actions) {

        static MessageDetailView of(Detail detail) {
            return new MessageDetailView(OutboxMessageView.of(detail.message()), detail.message().lastError(),
                    detail.actions().stream().map(a -> new ActionView(a.action(), a.operatorId(), a.reason(),
                            a.fromStatus(), a.fromErrorCode(), a.createdAt())).toList());
        }
    }

    private final OutboxOperations operations;
    private final AccessPolicy access;

    OutboxOperationsController(OutboxOperations operations, AccessPolicy access) {
        this.operations = operations;
        this.access = access;
    }

    @Operation(summary = "List failed messages",
            description = "OPERATOR only. Oldest first; pass the last id of a page as `afterId` to get the next one.")
    @ApiResponse(responseCode = "200", description = "One page; empty when nothing needs attention")
    @ApiResponse(responseCode = "400", description = "Unknown status or limit out of range")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @GetMapping
    List<OutboxMessageView> list(Caller caller, @RequestParam(defaultValue = "FAILED") @NotEmpty Set<Status> status,
            @RequestParam(defaultValue = "0") @Min(0) long afterId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
        access.operateOutbox(caller);
        return operations.list(status, afterId, limit).stream().map(OutboxMessageView::of).toList();
    }

    @Operation(summary = "Get a message with its operator actions", description = "OPERATOR only.")
    @ApiResponse(responseCode = "200", description = "The message, its last error and who did what to it")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "No such message")
    @GetMapping("/{id}")
    MessageDetailView get(Caller caller, @PathVariable long id) {
        access.operateOutbox(caller);
        return MessageDetailView.of(operations.find(id));
    }

    @Operation(summary = "Replay a failed message",
            description = "OPERATOR only. "
                    + "Queues it again with its original ledger request id; it is sent within seconds. Fix the cause "
                    + "in the ledger first, or the same rejection comes back. A state change is refused once a later one "
                    + "of the same key was delivered or is waiting. A message already waiting is left alone.")
    @ApiResponse(responseCode = "200", description = "The message as it stands now")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "No such message")
    @ApiResponse(responseCode = "409", description = "Delivered, discarded, or out of date")
    @PostMapping("/{id}/replay")
    MessageDetailView replay(Caller caller, @PathVariable long id) {
        access.operateOutbox(caller);
        return MessageDetailView.of(operations.replay(id, caller.id()));
    }

    @Operation(summary = "Discard a failed message",
            description = "OPERATOR only, with a reason. "
                    + "Final: it is never sent. Discarding it again changes nothing.")
    @ApiResponse(responseCode = "200", description = "The discarded message")
    @ApiResponse(responseCode = "400", description = "No reason given")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "No such message")
    @ApiResponse(responseCode = "409", description = "Waiting or delivered")
    @PostMapping("/{id}/discard")
    MessageDetailView discard(Caller caller, @PathVariable long id, @Valid @RequestBody DiscardBody body) {
        access.operateOutbox(caller);
        return MessageDetailView.of(operations.discard(id, caller.id(), body.reason()));
    }
}
