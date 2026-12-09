package io.github.yitingzhiqi.trustscf.spike.vm.cloud;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.PropertyKeyConst;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Real round trip against a Nacos 3 server in a throwaway container:
 * config is read from Nacos at startup and the app registers itself.
 * Runs only in {@code make test-integration} (remote/CI environments, never a laptop).
 */
@Testcontainers
class NacosRoundTripIT {

    private static final String DATA_ID = "vm-cloud.yaml";
    private static final String GROUP = "DEFAULT_GROUP";
    private static final String GREETING_CONFIG = "trustscf:\n  greeting: hello-from-nacos\n";
    private static final int HTTP_PORT = 8848;
    private static final int GRPC_PORT = 9848;

    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> NACOS = new GenericContainer<>(
            DockerImageName.parse(System.getProperty("nacos.image", "nacos/nacos-server:v3.1.1")))
            .withEnv("MODE", "standalone")
            .withEnv("NACOS_AUTH_ENABLE", "false")
            // Nacos 3 refuses to boot without these, even with auth disabled. Throwaway test values.
            .withEnv("NACOS_AUTH_TOKEN", java.util.Base64.getEncoder().encodeToString(
                    (UUID.randomUUID() + UUID.randomUUID().toString()).getBytes(java.nio.charset.StandardCharsets.UTF_8)))
            .withEnv("NACOS_AUTH_IDENTITY_KEY", "it-key")
            .withEnv("NACOS_AUTH_IDENTITY_VALUE", UUID.randomUUID().toString())
            .withExposedPorts(HTTP_PORT, GRPC_PORT)
            .waitingFor(Wait.forLogMessage(".*Nacos started successfully.*", 1)
                    .withStartupTimeout(Duration.ofMinutes(4)));

    private static String serverAddr;
    private static ConfigService configService;
    private static NamingService namingService;
    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void startAppAgainstNacos() throws Exception {
        // The Nacos client derives the gRPC port as HTTP port + offset (default 1000).
        // Testcontainers maps both ports randomly, so tell the client the real offset.
        int httpPort = NACOS.getMappedPort(HTTP_PORT);
        int grpcPort = NACOS.getMappedPort(GRPC_PORT);
        System.setProperty("nacos.server.grpc.port.offset", String.valueOf(grpcPort - httpPort));
        serverAddr = NACOS.getHost() + ":" + httpPort;

        var props = new Properties();
        props.put(PropertyKeyConst.SERVER_ADDR, serverAddr);
        configService = NacosFactory.createConfigService(props);
        namingService = NacosFactory.createNamingService(props);

        assertThat(configService.publishConfig(DATA_ID, GROUP, GREETING_CONFIG, "yaml")).isTrue();
        awaitTrue(Duration.ofSeconds(30), () -> {
            try {
                return configService.getConfig(DATA_ID, GROUP, 3000) != null;
            } catch (Exception e) {
                return false;
            }
        });

        // Command-line args, not builder.properties(): the latter are "default properties"
        // with the lowest precedence and would lose to application.yml.
        app = new SpringApplicationBuilder(VmCloudApplication.class).run(
                "--server.port=0",
                "--spring.cloud.nacos.server-addr=" + serverAddr,
                "--spring.cloud.nacos.username=",
                "--spring.cloud.nacos.password=",
                // Not optional here: startup must fail if Nacos config cannot be read.
                "--spring.config.import=nacos:" + DATA_ID);
    }

    @AfterAll
    static void shutdown() throws Exception {
        if (app != null) {
            app.close();
        }
        if (configService != null) {
            configService.shutDown();
        }
        if (namingService != null) {
            namingService.shutDown();
        }
        System.clearProperty("nacos.server.grpc.port.offset");
    }

    @Test
    void readsConfigurationFromNacos() throws Exception {
        assertThat(httpGet("/api/greeting")).isEqualTo("hello-from-nacos");
    }

    @Test
    void registersItselfInNacosAndIsVisibleThroughDiscoveryClient() {
        var discoveryClient = app.getBean(DiscoveryClient.class);
        awaitTrue(Duration.ofSeconds(30), () -> !discoveryClient.getInstances("vm-cloud").isEmpty());

        var instance = discoveryClient.getInstances("vm-cloud").getFirst();
        assertThat(instance.getPort()).isEqualTo(localPort());
    }

    @Test
    void healthIsUpWhileConnectedToNacos() throws Exception {
        assertThat(httpGet("/actuator/health")).contains("\"status\":\"UP\"");
    }

    @Test
    void allowsAnonymousConfigurationRead() throws NacosException {
        assertThat(configService.getConfig(DATA_ID, GROUP, 3000)).isEqualTo(GREETING_CONFIG);
    }

    @Test
    void allowsAnonymousServiceRegistration() throws NacosException {
        String service = "anonymous-nacos-it";
        String host = "127.0.0.1";
        int port = 8087;
        namingService.registerInstance(service, host, port);
        try {
            // Query the server without a subscription or a cached service view.
            assertThat(namingService.getAllInstances(service, false)).singleElement().satisfies(instance -> {
                assertThat(instance.getIp()).isEqualTo(host);
                assertThat(instance.getPort()).isEqualTo(port);
            });
        } finally {
            namingService.deregisterInstance(service, host, port);
        }
    }

    private static int localPort() {
        return ((WebServerApplicationContext) app).getWebServer().getPort();
    }

    private static String httpGet(String path) throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + localPort() + path)).build();
            return http.send(request, HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    private static void awaitTrue(Duration timeout, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("Condition not met within " + timeout);
    }
}
