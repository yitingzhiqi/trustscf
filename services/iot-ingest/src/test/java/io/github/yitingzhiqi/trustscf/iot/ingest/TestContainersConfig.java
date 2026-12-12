package io.github.yitingzhiqi.trustscf.iot.ingest;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Throwaway EMQX, Kafka and Redis, same images as deploy/compose/compose.yml. Used by the
 * integration tests and by {@link TestIotIngestApplication} ({@code make dev-run S=iot-ingest}).
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestContainersConfig {

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        return new GenericContainer<>(DockerImageName.parse("redis:8.4.9-alpine")).withExposedPorts(6379);
    }

    @Bean
    @ServiceConnection
    KafkaContainer kafka() {
        return new KafkaContainer(DockerImageName.parse("apache/kafka:4.3.2"));
    }

    @Bean
    GenericContainer<?> emqx() {
        return new GenericContainer<>(DockerImageName.parse("emqx/emqx:5.10.6"))
                // The exec-based CLI uses the same node address as the broker process.
                .withEnv("EMQX_NODE__NAME", "emqx@127.0.0.1")
                .withExposedPorts(1883)
                .waitingFor(Wait.forLogMessage(".*is running now.*", 1));
    }

    /** EMQX has no Spring Boot service connection: hand its mapped port to trustscf.iot.mqtt.*. */
    @Bean
    DynamicPropertyRegistrar emqxProperties(GenericContainer<?> emqx) {
        return registry -> {
            registry.add("trustscf.iot.mqtt.host", emqx::getHost);
            registry.add("trustscf.iot.mqtt.port", () -> emqx.getMappedPort(1883));
        };
    }
}
