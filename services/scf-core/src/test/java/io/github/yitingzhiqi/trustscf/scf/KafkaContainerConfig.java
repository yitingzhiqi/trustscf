package io.github.yitingzhiqi.trustscf.scf;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Throwaway Kafka for the business events (T111), same image as iot-ingest's tests. Separate from
 * {@link TestContainersConfig} so tests that never publish do not pay for a broker.
 */
@TestConfiguration(proxyBeanMethods = false)
public class KafkaContainerConfig {

    @Bean
    @ServiceConnection
    KafkaContainer kafka() {
        return new KafkaContainer(DockerImageName.parse("apache/kafka:4.3.2"));
    }
}
