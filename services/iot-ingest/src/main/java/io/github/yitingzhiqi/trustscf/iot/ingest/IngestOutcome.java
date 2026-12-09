package io.github.yitingzhiqi.trustscf.iot.ingest;

/** What happened to one MQTT message. Each value is a metric tag ({@code iot.ingest.messages}). */
public enum IngestOutcome {

    ACCEPTED(Result.ACCEPTED),
    /** Same deviceId:seq already written to Kafka (QoS 1 redelivery or device retry). */
    DUPLICATE(Result.DUPLICATE),
    /**
     * Another attempt holds the claim on the same deviceId:seq (another instance, or one that
     * died mid-write). Not acknowledged: retried until the claim is DONE (then DUPLICATE) or
     * expires (then processed), so a crash before the Kafka write can never lose the reading.
     */
    IN_PROGRESS(Result.RETRY),
    TOO_LARGE(Result.REJECTED),
    TOPIC_MISMATCH(Result.REJECTED),
    UNKNOWN_DEVICE(Result.REJECTED),
    BAD_SIGNATURE(Result.REJECTED),
    MALFORMED(Result.REJECTED),
    /** Older than the dedupe window: it could no longer be told apart from a replay. */
    STALE(Result.REJECTED),
    FUTURE(Result.REJECTED);

    /** Coarse result, the {@code result} metric tag. */
    public enum Result {
        ACCEPTED, DUPLICATE, REJECTED,
        /** Decided later: the MQTT message must not be acknowledged yet. */
        RETRY
    }

    private final Result result;

    IngestOutcome(Result result) {
        this.result = result;
    }

    public Result result() {
        return result;
    }
}
