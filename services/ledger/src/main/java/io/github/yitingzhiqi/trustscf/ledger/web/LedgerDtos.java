package io.github.yitingzhiqi.trustscf.ledger.web;

import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerEvent;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import io.github.yitingzhiqi.trustscf.ledger.outbox.LedgerMessage;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;

/** HTTP request and response bodies. Hashes travel as 64 lowercase or uppercase hex digits. */
final class LedgerDtos {

    static final String KEY_PATTERN = "[A-Za-z0-9][A-Za-z0-9:._-]*";
    static final String HASH_PATTERN = "(0[xX])?[0-9a-fA-F]{64}";

    private LedgerDtos() {
    }

    record AnchorBody(
            @Schema(example = "DOC:CONTRACT-0001:v1")
            @NotBlank @Size(max = 128) @Pattern(regexp = KEY_PATTERN) String businessKey,
            @Schema(example = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08")
            @NotBlank @Pattern(regexp = HASH_PATTERN) String hash) {
    }

    record StateChangeBody(
            @Schema(example = "RCV-0001")
            @NotBlank @Size(max = 128) @Pattern(regexp = KEY_PATTERN) String businessKey,
            @Schema(example = "RCV-0001-confirm")
            @NotBlank @Size(max = 128) @Pattern(regexp = KEY_PATTERN) String requestId,
            @NotNull ReceivableState from,
            @NotNull ReceivableState to) {
    }

    /** Where a write request stands. {@code applied} is false when the chain already held the fact. */
    record MessageView(
            long messageId,
            LedgerMessage.Kind kind,
            String businessKey,
            String hash,
            String requestId,
            ReceivableState from,
            ReceivableState to,
            LedgerMessage.Status status,
            int attempts,
            Instant nextAttemptAt,
            String lastErrorCode,
            String txHash,
            Long blockNumber,
            Boolean applied,
            Boolean duplicate,
            Instant createdAt) {

        static MessageView of(LedgerMessage m, Boolean duplicate) {
            return new MessageView(m.id(), m.kind(), m.businessKey(), m.digestHex(), m.requestId(), m.fromState(),
                    m.toState(), m.status(), m.attempts(),
                    m.status() == LedgerMessage.Status.PENDING ? m.nextAttemptAt() : null,
                    m.lastErrorCode(), m.txHash(), m.blockNumber(), m.applied(), duplicate, m.createdAt());
        }
    }

    record VerifyView(VerifyResult.Status status, String onChainHash) {
        static VerifyView of(VerifyResult result) {
            return new VerifyView(result.status(), result.onChain().map(Digest::toHex).orElse(null));
        }
    }

    record EventView(LedgerEvent.Kind kind, String hash, ReceivableState from, ReceivableState to, long blockNumber,
            Instant timestamp) {
        static EventView of(LedgerEvent e) {
            return new EventView(e.kind(), e.hash() == null ? null : e.hash().toHex(), e.from(), e.to(),
                    e.blockNumber(), e.timestamp());
        }
    }
}
