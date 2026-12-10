package io.github.yitingzhiqi.trustscf.knowledge;

import java.time.Duration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Throwaway MySQL and SeaweedFS, same images as deploy/compose/compose.yml. Used by the integration tests and
 * by {@link TestKnowledgeApplication} ({@code make dev-run S=knowledge}).
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestContainersConfig {

    /** Throwaway credentials of the throwaway store; never used anywhere else. */
    static final String S3_ACCESS = "knowledge-it";
    static final String S3_SECRET = "knowledge-it-secret";

    @Bean
    @ServiceConnection
    MySQLContainer mysql() {
        return new MySQLContainer(DockerImageName.parse("mysql:8.4.13")).withDatabaseName("trustscf_knowledge");
    }

    @Bean
    GenericContainer<?> seaweedfs() {
        return new GenericContainer<>(DockerImageName.parse("chrislusf/seaweedfs:4.57"))
                .withCopyToContainer(Transferable.of("{\"identities\":[{\"name\":\"it\",\"credentials\":[{\"accessKey\":\""
                        + S3_ACCESS + "\",\"secretKey\":\"" + S3_SECRET + "\"}],\"actions\":[\"Admin\",\"Read\","
                        + "\"Write\",\"List\",\"Tagging\"]}]}"), "/etc/seaweedfs/s3.json")
                .withCommand("server", "-dir=/data", "-master.volumeSizeLimitMB=64", "-volume.max=0", "-s3",
                        "-s3.port=8333", "-s3.config=/etc/seaweedfs/s3.json")
                .withExposedPorts(8333)
                .waitingFor(Wait.forLogMessage(".*Starting S3 API Server.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(2)));
    }

    /** SeaweedFS has no Spring Boot service connection: hand its endpoint to trustscf.knowledge.storage.*. */
    @Bean
    DynamicPropertyRegistrar s3Properties(GenericContainer<?> seaweedfs) {
        return registry -> {
            registry.add("trustscf.knowledge.storage.endpoint",
                    () -> "http://" + seaweedfs.getHost() + ":" + seaweedfs.getMappedPort(8333));
            registry.add("trustscf.knowledge.storage.access-key", () -> S3_ACCESS);
            registry.add("trustscf.knowledge.storage.secret-key", () -> S3_SECRET);
        };
    }
}
