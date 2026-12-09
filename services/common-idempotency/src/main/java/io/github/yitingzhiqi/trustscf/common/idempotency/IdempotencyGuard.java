package io.github.yitingzhiqi.trustscf.common.idempotency;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Fast-path idempotency on a shared store (Redis), as a two-phase record per key:
 *
 * <ol>
 *   <li>{@link #begin}: the first caller sets the key to {@code PROCESSING:<token>} for at most
 *       {@code processingTtl}; concurrent duplicates see {@link Claim#IN_PROGRESS}.</li>
 *   <li>{@link #complete}: after the work committed, the owner flips the key to {@code DONE} for
 *       {@code doneTtl}; later duplicates see {@link Claim#DONE}.</li>
 *   <li>{@link #abort}: after a failure the owner deletes the key so a retry is processed.</li>
 * </ol>
 *
 * If the owner dies between 1 and 2, the PROCESSING key expires and a redelivery is processed
 * again: at-least-once, never lost. That window, and a Redis failover that loses keys, are why
 * the durable guard ({@link IdempotencyRecordRepository}, a unique index written in the business
 * transaction) is still required for anything that must not happen twice.
 */
public class IdempotencyGuard {

    static final String DONE = "DONE";
    private static final String PROCESSING_PREFIX = "PROCESSING:";

    /** Outcome of {@link #begin}. */
    public enum Claim {
        /** Caller owns the key and must call {@link #complete} or {@link #abort}. */
        ACQUIRED,
        /** Another attempt is processing the same key right now; retry later. */
        IN_PROGRESS,
        /** Already processed successfully; skip or answer as a duplicate. */
        DONE
    }

    /** Result of {@link #begin}: the claim, plus the owner token when acquired. */
    public record Attempt(Claim claim, String token) {
    }

    private final IdempotencyStore store;
    private final String keyPrefix;

    public IdempotencyGuard(IdempotencyStore store, String keyPrefix) {
        this.store = Objects.requireNonNull(store, "store");
        this.keyPrefix = Objects.requireNonNull(keyPrefix, "keyPrefix");
    }

    public Attempt begin(String key, Duration processingTtl) {
        var token = PROCESSING_PREFIX + UUID.randomUUID();
        if (store.putIfAbsent(fullKey(key), token, processingTtl)) {
            return new Attempt(Claim.ACQUIRED, token);
        }
        if (DONE.equals(store.get(fullKey(key)))) {
            return new Attempt(Claim.DONE, null);
        }
        // Either PROCESSING, or it expired a moment ago: report busy, the retry will acquire it.
        return new Attempt(Claim.IN_PROGRESS, null);
    }

    /** Marks success. Returns false if the claim was lost (expired and taken by another attempt). */
    public boolean complete(String key, String token, Duration doneTtl) {
        return store.replaceIfEquals(fullKey(key), token, DONE, doneTtl);
    }

    /** Releases the key after a failure. Only the owner can release it. */
    public boolean abort(String key, String token) {
        return store.deleteIfEquals(fullKey(key), token);
    }

    /**
     * Runs {@code work} at most once per key while the DONE record lives. Duplicates fail with
     * {@link CommonErrorCode#DUPLICATE_REQUEST} or {@link CommonErrorCode#REQUEST_IN_PROGRESS};
     * a failed run releases the key so the caller can retry.
     */
    public <T> T execute(String key, Duration processingTtl, Duration doneTtl, Supplier<T> work) {
        var attempt = begin(key, processingTtl);
        switch (attempt.claim()) {
            case DONE -> throw new BusinessException(CommonErrorCode.DUPLICATE_REQUEST);
            case IN_PROGRESS -> throw new BusinessException(CommonErrorCode.REQUEST_IN_PROGRESS);
            case ACQUIRED -> {
                // Handled below.
            }
        }
        T result;
        try {
            result = work.get();
        } catch (RuntimeException | Error e) {
            abort(key, attempt.token());
            throw e;
        }
        complete(key, attempt.token(), doneTtl);
        return result;
    }

    private String fullKey(String key) {
        return keyPrefix + key;
    }
}
