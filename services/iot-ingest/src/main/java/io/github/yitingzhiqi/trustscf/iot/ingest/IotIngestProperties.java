package io.github.yitingzhiqi.trustscf.iot.ingest;

import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code trustscf.iot.*}. Connection details come from the environment (TRUSTSCF_IOT_MQTT_HOST,
 * TRUSTSCF_IOT_MQTT_PASSWORD, ...), never from the repository.
 *
 * @param env           environment prefix of every MQTT and Kafka topic (AGENTS.md 5.1)
 * @param dedupeWindow  how long an accepted {@code deviceId:seq} is remembered; readings older
 *                      than this are rejected as STALE, so a duplicate can never slip past the window
 * @param maxClockSkew  how far in the future a device timestamp may be
 * @param processingTtl how long an in-flight claim lives if the instance dies mid-message
 * @param maxPayloadBytes larger MQTT payloads are rejected before any parsing
 * @param kafkaPartitions partitions of the telemetry topic when this service creates it
 * @param kafkaSendTimeout how long one Kafka write may take before it is retried
 */
@ConfigurationProperties("trustscf.iot")
public record IotIngestProperties(
        @DefaultValue("dev") String env,
        @DefaultValue("24h") Duration dedupeWindow,
        @DefaultValue("5m") Duration maxClockSkew,
        @DefaultValue("30s") Duration processingTtl,
        @DefaultValue("4096") int maxPayloadBytes,
        @DefaultValue("3") int kafkaPartitions,
        @DefaultValue("10s") Duration kafkaSendTimeout,
        @DefaultValue Mqtt mqtt) {

    public IotIngestProperties {
        if (!IotTopics.isValidId(env)) {
            throw new IllegalArgumentException("trustscf.iot.env must match [A-Za-z0-9_-]{1,64}");
        }
        // A Kafka send that outlives its Redis claim could be written twice (the claim expires and a
        // resend is processed). Producer max.block.ms (5s in application.yml) + this wait must stay
        // inside the claim, so require the claim to be at least twice the confirmation wait.
        if (processingTtl.compareTo(kafkaSendTimeout.multipliedBy(2)) < 0) {
            throw new IllegalArgumentException("trustscf.iot.processing-ttl must be at least twice trustscf.iot.kafka-send-timeout");
        }
    }

    /**
     * @param enabled         false starts the service without the MQTT subscriber (tests, tools)
     * @param clientId        must be unique per instance and stable across restarts, so the
     *                        broker can resume the persistent session and resend unacknowledged messages
     * @param sharedGroup     instances in one group share the load ({@code $share/<group>/...})
     * @param sessionExpiry   how long the broker keeps the session (and unacked messages) while
     *                        this instance is away
     * @param workers         number of device lanes, each with one worker
     * @param laneCapacity    number of queued messages per lane before the receiver blocks
     */
    public record Mqtt(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("localhost") String host,
            @DefaultValue("1883") int port,
            @DefaultValue("iot-ingest-local") String clientId,
            @DefaultValue("iot-ingest") String sharedGroup,
            String username,
            String password,
            @DefaultValue("1h") Duration sessionExpiry,
            @DefaultValue("8") int workers,
            @DefaultValue("256") int laneCapacity) {

        public Mqtt {
            if (workers < 1 || workers > 64) {
                throw new IllegalArgumentException("trustscf.iot.mqtt.workers must be between 1 and 64");
            }
            if (laneCapacity < 1) {
                throw new IllegalArgumentException("trustscf.iot.mqtt.lane-capacity must be at least 1");
            }
        }

        @Override
        public String toString() {
            // Never print the password (AGENTS.md section 7).
            return "Mqtt[host=" + host + ", port=" + port + ", clientId=" + clientId + ", sharedGroup=" + sharedGroup
                    + ", username=" + username + "]";
        }
    }

    public String kafkaTopic() {
        return IotTopics.telemetryKafka(env);
    }
}
