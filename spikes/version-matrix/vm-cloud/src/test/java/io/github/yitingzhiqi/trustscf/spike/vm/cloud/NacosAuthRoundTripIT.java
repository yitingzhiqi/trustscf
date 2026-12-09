package io.github.yitingzhiqi.trustscf.spike.vm.cloud;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.PropertyKeyConst;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.exception.NacosException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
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
 * Same round trip as {@link NacosRoundTripIT}, but against a Nacos 3 server with
 * authentication enabled, as on the remote dev host (T005 compose). A throwaway
 * account with read/write on the public namespace is created for the test:
 * valid credentials must read config and register; invalid ones must fail startup.
 */
@Testcontainers
class NacosAuthRoundTripIT {

    private static final String DATA_ID = "vm-cloud.yaml";
    private static final String GROUP = "DEFAULT_GROUP";
    private static final int HTTP_PORT = 8848;
    private static final int GRPC_PORT = 9848;
    private static final int CONSOLE_PORT = 8080;
    private static final String ADMIN = "nacos";
    private static final String ADMIN_PASSWORD = "it-admin-" + UUID.randomUUID();
    private static final String APP_USER = "it-user";
    private static final String APP_PASSWORD = "it-pass-" + UUID.randomUUID();
    private static final Pattern ACCESS_TOKEN = Pattern.compile("\"accessToken\"\\s*:\\s*\"([^\"]+)\"");

    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> NACOS = new GenericContainer<>(
            DockerImageName.parse(System.getProperty("nacos.image", "nacos/nacos-server:v3.1.1")))
            .withEnv("MODE", "standalone")
            .withEnv("NACOS_AUTH_ENABLE", "true")
            // Throwaway test secrets, generated per run.
            .withEnv("NACOS_AUTH_TOKEN", Base64.getEncoder().encodeToString(
                    (UUID.randomUUID() + UUID.randomUUID().toString()).getBytes(StandardCharsets.UTF_8)))
            .withEnv("NACOS_AUTH_IDENTITY_KEY", "it-key")
            .withEnv("NACOS_AUTH_IDENTITY_VALUE", UUID.randomUUID().toString())
            .withExposedPorts(HTTP_PORT, GRPC_PORT, CONSOLE_PORT)
            .waitingFor(Wait.forLogMessage(".*Nacos started successfully.*", 1)
                    .withStartupTimeout(Duration.ofMinutes(4)));

    private static String serverAddr;
    private static ConfigService adminConfig;
    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void createAccountAndStartApp() throws Exception {
        int httpPort = NACOS.getMappedPort(HTTP_PORT);
        int grpcPort = NACOS.getMappedPort(GRPC_PORT);
        System.setProperty("nacos.server.grpc.port.offset", String.valueOf(grpcPort - httpPort));
        serverAddr = NACOS.getHost() + ":" + httpPort;

        // Nacos 3 admin API lives on the console port: set the initial admin password,
        // then create a non-admin user with read/write on the public namespace only.
        String console = "http://" + NACOS.getHost() + ":" + NACOS.getMappedPort(CONSOLE_PORT);
        // The console port opens a little after the "started" log line; retry until it answers.
        awaitTrue(Duration.ofSeconds(60), () -> {
            try {
                post(console + "/v3/auth/user/admin", Map.of("password", ADMIN_PASSWORD), 200);
                return true;
            } catch (java.io.IOException | AssertionError e) {
                return false;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        String token = extractToken(post(console + "/v3/auth/user/login",
                Map.of("username", ADMIN, "password", ADMIN_PASSWORD), 200));
        String auth = "?accessToken=" + enc(token);
        post(console + "/v3/auth/user" + auth, Map.of("username", APP_USER, "password", APP_PASSWORD), 200);
        post(console + "/v3/auth/role" + auth, Map.of("role", "it-role", "username", APP_USER), 200);
        post(console + "/v3/auth/permission" + auth,
                Map.of("role", "it-role", "resource", "public:*:*", "action", "rw"), 200);

        var props = new Properties();
        props.put(PropertyKeyConst.SERVER_ADDR, serverAddr);
        props.put(PropertyKeyConst.USERNAME, ADMIN);
        props.put(PropertyKeyConst.PASSWORD, ADMIN_PASSWORD);
        adminConfig = NacosFactory.createConfigService(props);
        assertThat(adminConfig.publishConfig(DATA_ID, GROUP,
                "trustscf:\n  greeting: hello-from-secured-nacos\n", "yaml")).isTrue();
        awaitTrue(Duration.ofSeconds(30), () -> {
            try {
                return adminConfig.getConfig(DATA_ID, GROUP, 3000) != null;
            } catch (Exception e) {
                return false;
            }
        });

        app = startApp(APP_USER, APP_PASSWORD);
    }

    @AfterAll
    static void shutdown() throws Exception {
        if (app != null) {
            app.close();
        }
        if (adminConfig != null) {
            adminConfig.shutDown();
        }
        System.clearProperty("nacos.server.grpc.port.offset");
    }

    @Test
    void readsConfigurationWithValidCredentials() throws Exception {
        assertThat(httpGet("/api/greeting")).isEqualTo("hello-from-secured-nacos");
    }

    @Test
    void registersWithValidCredentials() {
        var discoveryClient = app.getBean(DiscoveryClient.class);
        awaitTrue(Duration.ofSeconds(30), () -> !discoveryClient.getInstances("vm-cloud").isEmpty());
        assertThat(discoveryClient.getInstances("vm-cloud").getFirst().getPort()).isEqualTo(localPort());
    }

    @Test
    void refusesToStartWithInvalidCredentials() {
        // The config import is mandatory here, so a rejected login must stop startup
        // instead of silently running without Nacos configuration.
        assertThatThrownBy(() -> startApp(APP_USER, "wrong-" + UUID.randomUUID()).close())
                .isInstanceOf(Exception.class);
    }

    @Test
    void rejectsAnonymousConfigurationRead() throws NacosException {
        var client = NacosFactory.createConfigService(anonymousClientProperties());
        try {
            assertThatExceptionOfType(NacosException.class)
                    .isThrownBy(() -> client.getConfig(DATA_ID, GROUP, 3000))
                    .satisfies(error -> assertThat(error.getErrCode()).isEqualTo(NacosException.NO_RIGHT));
        } finally {
            client.shutDown();
        }
    }

    @Test
    void rejectsAnonymousServiceRegistration() throws NacosException {
        var client = NacosFactory.createNamingService(anonymousClientProperties());
        try {
            assertThatExceptionOfType(NacosException.class)
                    .isThrownBy(() -> client.registerInstance("anonymous-nacos-it", "127.0.0.1", 8087))
                    .satisfies(error -> assertThat(error.getErrCode()).isEqualTo(NacosException.NO_RIGHT));
        } finally {
            client.shutDown();
        }
    }

    private static Properties anonymousClientProperties() {
        var properties = new Properties();
        properties.setProperty(PropertyKeyConst.SERVER_ADDR, serverAddr);
        return properties;
    }

    private static ConfigurableApplicationContext startApp(String username, String password) {
        // Command-line args: highest precedence, beats application.yml.
        return new SpringApplicationBuilder(VmCloudApplication.class).run(
                "--server.port=0",
                "--spring.cloud.nacos.server-addr=" + serverAddr,
                "--spring.cloud.nacos.username=" + username,
                "--spring.cloud.nacos.password=" + password,
                "--spring.config.import=nacos:" + DATA_ID);
    }

    private static String post(String url, Map<String, String> form, int expectedStatus) throws Exception {
        String body = form.entrySet().stream()
                .map(e -> enc(e.getKey()) + "=" + enc(e.getValue()))
                .collect(Collectors.joining("&"));
        try (var http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            // Never include the body in the message: it may echo a password.
            assertThat(response.statusCode()).as("POST %s", URI.create(url).getPath()).isEqualTo(expectedStatus);
            return response.body();
        }
    }

    private static String extractToken(String loginResponse) {
        var matcher = ACCESS_TOKEN.matcher(loginResponse);
        assertThat(matcher.find()).as("login returned an access token").isTrue();
        return matcher.group(1);
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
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
