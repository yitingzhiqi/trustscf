package io.github.yitingzhiqi.trustscf.iot.ingest;

import io.github.yitingzhiqi.trustscf.common.idempotency.IdempotencyGuard;
import io.github.yitingzhiqi.trustscf.iot.api.DeviceSignatures;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.github.yitingzhiqi.trustscf.iot.api.TelemetryEvent;
import io.github.yitingzhiqi.trustscf.iot.api.TelemetryReading;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.util.Base64;
import java.util.EnumMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Decides what happens to one MQTT message, independent of the MQTT client:
 *
 * <ol>
 *   <li>size limit, then device id from the topic (never trust the body for routing);</li>
 *   <li>Ed25519 signature over the raw bytes with the registered key, before parsing anything;</li>
 *   <li>parse; body device id must equal the topic's; timestamp must be inside the dedupe window;</li>
 *   <li>idempotency on {@code <env>:deviceId:seq} (Redis two-phase claim), then one Kafka write.</li>
 * </ol>
 *
 * Every outcome is counted ({@code iot.ingest.messages{result,outcome}}) and returned. The caller
 * acknowledges every outcome except {@link IngestOutcome.Result#RETRY}: redelivering a rejected
 * message would never make it good. A failed Kafka write throws, after releasing the claim, so
 * the caller retries the same message.
 */
public class TelemetryProcessor {

    private static final Logger log = LoggerFactory.getLogger(TelemetryProcessor.class);

    private final IotIngestProperties properties;
    private final DeviceKeyRegistry keys;
    private final IdempotencyGuard guard;
    private final TelemetryPublisher publisher;
    private final JsonMapper json;
    private final Clock clock;
    private final Map<IngestOutcome, Counter> counters = new EnumMap<>(IngestOutcome.class);
    private final Counter lostClaims;
    private final Timer keyDuration;
    private final Timer verifyDuration;
    private final Timer parseDuration;
    private final Timer claimDuration;
    private final Timer publishDuration;
    private final Timer completeDuration;

    public TelemetryProcessor(IotIngestProperties properties, DeviceKeyRegistry keys, IdempotencyGuard guard,
            TelemetryPublisher publisher, JsonMapper json, Clock clock, MeterRegistry meters) {
        this.properties = properties;
        this.keys = keys;
        this.guard = guard;
        this.publisher = publisher;
        this.json = json;
        this.clock = clock;
        for (var outcome : IngestOutcome.values()) {
            counters.put(outcome, Counter.builder("iot.ingest.messages")
                    .description("MQTT telemetry messages by outcome")
                    .tag("result", outcome.result().name().toLowerCase())
                    .tag("outcome", outcome.name().toLowerCase())
                    .register(meters));
        }
        lostClaims = Counter.builder("iot.ingest.claims.lost")
                .description("Accepted readings whose idempotency claim expired before Kafka confirmed")
                .register(meters);
        keyDuration = stageTimer(meters, "key");
        verifyDuration = stageTimer(meters, "verify");
        parseDuration = stageTimer(meters, "parse");
        claimDuration = stageTimer(meters, "claim");
        publishDuration = stageTimer(meters, "publish");
        completeDuration = stageTimer(meters, "complete");
    }

    private static Timer stageTimer(MeterRegistry meters, String stage) {
        return Timer.builder("iot.ingest.stage.duration")
                .description("Time spent in a telemetry processing stage")
                .tag("stage", stage)
                .publishPercentiles(0.5, 0.99)
                .register(meters);
    }

    public IngestOutcome process(String topic, byte[] payload, String signature) {
        var outcome = decide(topic, payload, signature);
        counters.get(outcome).increment();
        if (outcome.result() == IngestOutcome.Result.REJECTED) {
            // Topic only: the payload may be attacker-controlled and is not logged.
            log.warn("Rejected telemetry on {}: {}", topic, outcome);
        }
        return outcome;
    }

    private IngestOutcome decide(String topic, byte[] payload, String signature) {
        if (payload.length > properties.maxPayloadBytes()) {
            return IngestOutcome.TOO_LARGE;
        }
        var deviceId = IotTopics.deviceIdOf(properties.env(), topic);
        if (deviceId == null) {
            return IngestOutcome.TOPIC_MISMATCH;
        }
        var key = keyDuration.record(() -> keys.find(deviceId));
        if (key == null) {
            return IngestOutcome.UNKNOWN_DEVICE;
        }
        if (!verifyDuration.record(() -> DeviceSignatures.verify(key, payload, signature))) {
            return IngestOutcome.BAD_SIGNATURE;
        }
        var reading = parseDuration.record(() -> parse(payload));
        if (reading == null || reading.ts() == null || reading.seq() <= 0) {
            return IngestOutcome.MALFORMED;
        }
        if (!deviceId.equals(reading.deviceId())) {
            // Signed by this device but claims to be another: never let one device write for another.
            return IngestOutcome.TOPIC_MISMATCH;
        }
        var now = clock.instant();
        if (reading.ts().isBefore(now.minus(properties.dedupeWindow()))) {
            return IngestOutcome.STALE;
        }
        if (reading.ts().isAfter(now.plus(properties.maxClockSkew()))) {
            return IngestOutcome.FUTURE;
        }
        return forward(reading, payload, signature);
    }

    private TelemetryReading parse(byte[] payload) {
        try {
            var body = json.readTree(payload);
            if (body == null || !body.isObject()) {
                // Includes a signed JSON null, which would bind to a null reading.
                return null;
            }
            var transportEnd = body.path("transportEnd");
            if (!transportEnd.isMissingNode() && !transportEnd.isBoolean()) {
                return null;
            }
            return json.treeToValue(body, TelemetryReading.class);
        } catch (JacksonException e) {
            return null;
        }
    }

    private IngestOutcome forward(TelemetryReading reading, byte[] payload, String signature) {
        var eventId = reading.eventId();
        // Environments may share one Redis (AGENTS.md 5.1): the key carries the env like the topics do.
        var key = properties.env() + ":" + eventId;
        var attempt = claimDuration.record(() -> guard.begin(key, properties.processingTtl()));
        switch (attempt.claim()) {
            case DONE -> {
                return IngestOutcome.DUPLICATE;
            }
            case IN_PROGRESS -> {
                return IngestOutcome.IN_PROGRESS;
            }
            case ACQUIRED -> {
                // Handled below.
            }
        }
        var event = new TelemetryEvent(TelemetryEvent.SCHEMA_VERSION, eventId, clock.instant(), reading,
                Base64.getEncoder().encodeToString(payload), signature);
        try {
            publishDuration.record(() -> publisher.publish(event));
        } catch (RuntimeException e) {
            guard.abort(key, attempt.token());
            throw e;
        }
        // Keep DONE a little longer than the window, so a reading at the edge cannot sneak back in.
        if (!completeDuration.record(() ->
                guard.complete(key, attempt.token(), properties.dedupeWindow().plus(properties.maxClockSkew())))) {
            // The claim expired before Kafka confirmed (should not happen with the configured bounds,
            // see IotIngestProperties). Kafka has the record; a later resend may be written again, so
            // make it visible instead of silently acknowledging.
            lostClaims.increment();
            log.warn("Idempotency claim for {} expired before the Kafka write was confirmed", eventId);
        }
        return IngestOutcome.ACCEPTED;
    }
}
