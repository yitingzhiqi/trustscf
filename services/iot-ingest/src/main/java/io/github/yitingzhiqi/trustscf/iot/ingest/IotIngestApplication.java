package io.github.yitingzhiqi.trustscf.iot.ingest;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Receives signed cold-chain telemetry from EMQX (MQTT 5, QoS 1), verifies the device
 * signature, drops duplicates by {@code deviceId + seq} and writes each reading to Kafka once.
 * See docs/iot/telemetry-messages.md and ADR-0009.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class IotIngestApplication {

    public static void main(String[] args) {
        SpringApplication.run(IotIngestApplication.class, args);
    }
}
