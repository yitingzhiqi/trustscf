package io.github.yitingzhiqi.trustscf.knowledge;

import java.time.Duration;
import java.util.List;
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
 * Throwaway MySQL, SeaweedFS, Milvus and Elasticsearch, same images as deploy/compose/compose.yml. Used by the integration tests and
 * by {@link TestKnowledgeApplication} ({@code make dev-run S=knowledge}).
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestContainersConfig {

    /** Throwaway credentials of the throwaway store; never used anywhere else. */
    static final String S3_ACCESS = "knowledge-it";
    static final String S3_SECRET = "knowledge-it-secret";
    static final String ES_PASSWORD = "knowledge-it-es";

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

    /**
     * Standalone with embedded etcd and local storage, configured as in compose (the Testcontainers Milvus
     * module does not set the seccomp option Milvus needs).
     */
    @Bean
    GenericContainer<?> milvus() {
        return new GenericContainer<>(DockerImageName.parse("milvusdb/milvus:v2.6.27"))
                .withCommand("milvus", "run", "standalone")
                .withEnv("ETCD_USE_EMBED", "true")
                .withEnv("ETCD_DATA_DIR", "/var/lib/milvus/etcd")
                .withEnv("ETCD_CONFIG_PATH", "/milvus/configs/embedEtcd.yaml")
                .withEnv("COMMON_STORAGETYPE", "local")
                .withEnv("DEPLOY_MODE", "STANDALONE")
                .withCopyToContainer(Transferable.of(
                        "listen-client-urls: http://0.0.0.0:2379\nadvertise-client-urls: http://0.0.0.0:2379\n"),
                        "/milvus/configs/embedEtcd.yaml")
                .withCreateContainerCmdModifier(c -> c.getHostConfig().withSecurityOpts(List.of("seccomp=unconfined")))
                .withExposedPorts(19530, 9091)
                .waitingFor(Wait.forHttp("/healthz").forPort(9091).forStatusCode(200)
                        .withStartupTimeout(Duration.ofMinutes(3)));
    }

    /** Security on and plain HTTP, as in compose; single node, so no bootstrap checks on vm.max_map_count. */
    @Bean
    GenericContainer<?> elasticsearch() {
        return new GenericContainer<>(DockerImageName.parse("elasticsearch:9.5.7"))
                .withEnv("discovery.type", "single-node")
                .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
                .withEnv("ELASTIC_PASSWORD", ES_PASSWORD)
                .withEnv("xpack.security.enabled", "true")
                .withEnv("xpack.security.http.ssl.enabled", "false")
                .withEnv("xpack.security.transport.ssl.enabled", "false")
                .withEnv("xpack.ml.enabled", "false")
                .withExposedPorts(9200)
                .waitingFor(Wait.forHttp("/_cluster/health?wait_for_status=yellow&timeout=5s")
                        .withBasicCredentials("elastic", ES_PASSWORD)
                        .forStatusCode(200)
                        .withStartupTimeout(Duration.ofMinutes(3)));
    }

    /** Neither has a Spring Boot service connection: hand their endpoints to trustscf.knowledge.index.*. */
    @Bean
    DynamicPropertyRegistrar indexStoreProperties(GenericContainer<?> milvus, GenericContainer<?> elasticsearch) {
        return registry -> {
            registry.add("trustscf.knowledge.index.milvus.url",
                    () -> "http://" + milvus.getHost() + ":" + milvus.getMappedPort(19530));
            registry.add("trustscf.knowledge.index.elasticsearch.url",
                    () -> "http://" + elasticsearch.getHost() + ":" + elasticsearch.getMappedPort(9200));
            registry.add("trustscf.knowledge.index.elasticsearch.password", () -> ES_PASSWORD);
        };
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
