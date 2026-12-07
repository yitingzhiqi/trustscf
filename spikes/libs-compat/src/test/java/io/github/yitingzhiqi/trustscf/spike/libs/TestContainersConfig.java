package io.github.yitingzhiqi.trustscf.spike.libs;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Throwaway dependencies for integration tests. {@code @ServiceConnection} lets Spring Boot
 * read host/port/credentials straight from the containers, so no URL is hard-coded.
 * Runs only in {@code make test-integration} on a remote/CI host (AGENTS.md 5.1).
 * Image versions follow the remote environment: MySQL 8.4 LTS, Redis 7.4, Kafka 4.1.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestContainersConfig {

    @Bean
    @ServiceConnection
    MySQLContainer mysql() {
        return new MySQLContainer(DockerImageName.parse("mysql:8.4"))
                .withDatabaseName("trustscf_spike")
                .withUrlParam("serverTimezone", "UTC");
    }

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        return new GenericContainer<>(DockerImageName.parse("redis:7.4")).withExposedPorts(6379);
    }

    @Bean
    @ServiceConnection
    KafkaContainer kafka() {
        return new KafkaContainer(DockerImageName.parse("apache/kafka:4.1.1"));
    }
}
