package io.github.yitingzhiqi.trustscf.reconcile;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Throwaway MySQL, same image as deploy/compose/compose.yml. Used by the integration tests and by
 * {@link TestReconcileApplication} ({@code make dev-run S=reconcile}).
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestContainersConfig {

    @Bean
    @ServiceConnection
    MySQLContainer mysql() {
        return new MySQLContainer(DockerImageName.parse("mysql:8.4.13")).withDatabaseName("trustscf_reconcile");
    }
}
