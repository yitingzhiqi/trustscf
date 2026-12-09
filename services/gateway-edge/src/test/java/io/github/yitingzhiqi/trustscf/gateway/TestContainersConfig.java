package io.github.yitingzhiqi.trustscf.gateway;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Throwaway Redis, same image as deploy/compose/compose.yml. Used by {@link TestGatewayEdgeApplication}
 * ({@code make dev-run S=gateway-edge}).
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestContainersConfig {

    static final DockerImageName REDIS = DockerImageName.parse("redis:8.4.9-alpine");

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        return new GenericContainer<>(REDIS).withExposedPorts(6379);
    }
}
