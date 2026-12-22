package io.github.yitingzhiqi.trustscf.ledger.outbox;

import io.github.yitingzhiqi.trustscf.ledger.LedgerErrorCode;
import io.github.yitingzhiqi.trustscf.ledger.api.HashConflictException;
import io.github.yitingzhiqi.trustscf.ledger.api.IllegalStateTransitionException;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerService;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.RequestIdConflictException;
import io.github.yitingzhiqi.trustscf.ledger.api.StateMismatchException;
import io.github.yitingzhiqi.trustscf.ledger.api.TxReceipt;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sends one message to the chain and records the outcome. The chain call runs outside any database
 * transaction: the lease taken by {@link LedgerMessageRepository#claim} is what keeps two workers
 * from sending the same message at once, and every chain write is idempotent (ADR-0002), so a
 * retry after "timed out, but actually written" only gets {@code applied == false}.
 *
 * <p>Outcome rules:
 * <ul>
 *   <li>receipt: SUCCEEDED</li>
 *   <li>a rule of the contract said no (hash conflict, state mismatch, illegal transition,
 *       request id reused): FAILED, never retried on its own</li>
 *   <li>anything else ({@link LedgerUnavailableException}, an unexpected error): retried with
 *       exponential backoff, DEAD after the last attempt</li>
 * </ul>
 */
public class LedgerMessageDispatcher {

    private static final Logger log = LoggerFactory.getLogger(LedgerMessageDispatcher.class);

    private final LedgerMessageRepository messages;
    private final LedgerService ledger;
    private final RetryPolicy retryPolicy;
    private final Duration lease;
    private final Clock clock;

    public LedgerMessageDispatcher(LedgerMessageRepository messages, LedgerService ledger, RetryPolicy retryPolicy,
            Duration lease, Clock clock) {
        this.messages = messages;
        this.ledger = ledger;
        this.retryPolicy = retryPolicy;
        this.lease = lease;
        this.clock = clock;
    }

    /** Handles every due message, up to {@code batchSize}. Returns how many this worker attempted. */
    public int dispatchDue(int batchSize) {
        int attempted = 0;
        for (long id : messages.findDueIds(clock.instant(), batchSize)) {
            if (dispatch(id).isPresent()) {
                attempted++;
            }
        }
        return attempted;
    }

    /**
     * Attempts one message if it is due, not blocked by an earlier state change of the same key,
     * and nobody else holds it. Returns the message as stored
     * after the attempt, or empty when this worker did not get the lease.
     */
    public Optional<LedgerMessage> dispatch(long id) {
        Instant now = clock.instant();
        // Per-key order of state changes: wait for earlier ones (they may be in backoff after an outage).
        if (messages.isBlocked(id)) {
            return Optional.empty();
        }
        Optional<LedgerMessage> seen = messages.findById(id);
        if (seen.isEmpty() || seen.get().status() != LedgerMessage.Status.PENDING) {
            return Optional.empty();
        }
        LedgerMessage message = seen.get();
        // The claim checks the generation we just read, so our token cannot be another worker's;
        // the generation is never reset, so it cannot be a token from before a replay either.
        int attempt = message.attempts() + 1;
        long token = message.leaseGeneration() + 1;
        if (!messages.claim(id, message.leaseGeneration(), now, now.plus(lease))) {
            return Optional.empty();
        }
        try {
            TxReceipt receipt = switch (message.kind()) {
                case ANCHOR -> ledger.anchorHash(message.toAnchorRequest()).tx();
                case STATE_CHANGE -> ledger.recordStateChange(message.toStateChangeRequest());
            };
            messages.markSucceeded(id, token, receipt.txHash(), receipt.blockNumber(), receipt.applied(),
                    clock.instant());
            log.info("Ledger message {} ({} {}) on chain in block {}, applied={}", id, message.kind(),
                    message.businessKey(), receipt.blockNumber(), receipt.applied());
        } catch (HashConflictException e) {
            reject(message, token, LedgerErrorCode.HASH_CONFLICT, e);
        } catch (StateMismatchException e) {
            reject(message, token, LedgerErrorCode.STATE_MISMATCH, e);
        } catch (IllegalStateTransitionException e) {
            reject(message, token, LedgerErrorCode.ILLEGAL_TRANSITION, e);
        } catch (RequestIdConflictException e) {
            reject(message, token, LedgerErrorCode.REQUEST_ID_CONFLICT, e);
        } catch (RuntimeException e) {
            retryOrBury(message, attempt, token, e);
        }
        return messages.findById(id);
    }

    private void reject(LedgerMessage message, long token, LedgerErrorCode code, RuntimeException e) {
        messages.markFailed(message.id(), token, code.code(), e.getMessage(), clock.instant());
        log.warn("Ledger message {} ({} {}) rejected by the chain: {}", message.id(), message.kind(),
                message.businessKey(), code.code());
    }

    private void retryOrBury(LedgerMessage message, int attempt, long token, RuntimeException e) {
        // Unexpected errors keep their class name only: their message may carry internal details.
        boolean transientFailure = e instanceof LedgerUnavailableException;
        String code = transientFailure ? LedgerErrorCode.CHAIN_UNAVAILABLE.code() : "LEDGER.UNEXPECTED";
        String error = transientFailure ? e.getMessage() : e.getClass().getName();
        Instant now = clock.instant();
        if (retryPolicy.exhausted(attempt)) {
            messages.markDead(message.id(), token, code, error, now);
            log.error("Ledger message {} ({} {}) dead-lettered after {} attempts; replay it once the cause is fixed",
                    message.id(), message.kind(), message.businessKey(), attempt, e);
            return;
        }
        Duration backoff = retryPolicy.backoffAfter(attempt);
        messages.scheduleRetry(message.id(), token, now.plus(backoff), code, error, now);
        if (transientFailure) {
            log.warn("Ledger message {} attempt {} failed, chain unavailable; retry in {}", message.id(), attempt,
                    backoff);
        } else {
            log.error("Ledger message {} attempt {} failed unexpectedly; retry in {}", message.id(), attempt, backoff,
                    e);
        }
    }
}
