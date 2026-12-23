package io.github.yitingzhiqi.trustscf.keydemo;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;

/**
 * Rotates a vendor key under load against one real gateway process and a {@link FakeVendor} (T619, ADR-0043).
 * Both keys are made up at start, and the gateway process gets none of this shell's TRUSTSCF_* variables, so no
 * real key is read and no real model is called.
 */
public final class KeyRotationDemo {

    private static final int WORKERS = 8;
    private static final String KEY_FILE = "TRUSTSCF_DASHSCOPE_API_KEY";

    private final HttpClient http = HttpClient.newHttpClient();
    private final Map<Integer, LongAdder> statuses = new ConcurrentHashMap<>();
    private final String oldKey = "demo-old-" + UUID.randomUUID();
    private final String newKey = "demo-new-" + UUID.randomUUID();
    private final Path jar;
    private final Path log;
    private final Path keys;
    private final int port;

    private KeyRotationDemo(Path jar, Path work) throws IOException {
        this.jar = jar;
        this.log = work.resolve("gateway.log");
        this.keys = Files.createDirectories(work.resolve("model-keys"));
        try (var socket = new ServerSocket(0)) {
            this.port = socket.getLocalPort();
        }
    }

    public static void main(String[] args) {
        try {
            new KeyRotationDemo(Path.of(args[0]), Path.of(args[1])).run();
        } catch (Exception error) {
            System.err.println("FAILED " + error.getMessage());
            System.exit(1);
        }
        System.exit(0);
    }

    private void run() throws Exception {
        try (var vendor = new FakeVendor()) {
            vendor.create(oldKey);
            replaceKey(oldKey);
            Process gateway = start(vendor.url());
            Runtime.getRuntime().addShutdownHook(new Thread(gateway::destroyForcibly));
            try {
                await("gateway is ready", 90, () -> !gateway.isAlive() || ready());
                check(gateway.isAlive(), "gateway starts, see " + log);
                rotate(vendor, gateway);
            } finally {
                gateway.destroy();
                gateway.waitFor(20, TimeUnit.SECONDS);
            }
        }
        String output = Files.readString(log);
        check(!output.contains(oldKey) && !output.contains(newKey), "neither key appears in the gateway log");
        check(output.contains("provider_key_loaded") && output.contains("provider_key_ignored"),
                "the log records the key change and the ignored empty file");
    }

    private void rotate(FakeVendor vendor, Process gateway) throws Exception {
        var running = new AtomicBoolean(true);
        CompletableFuture<?>[] load = new CompletableFuture<?>[WORKERS];
        for (int i = 0; i < WORKERS; i++) {
            load[i] = CompletableFuture.runAsync(() -> {
                while (running.get()) {
                    count(call("ping"));
                }
            }, Thread::startVirtualThread);
        }
        Thread.sleep(2000);
        check(vendor.accepted(oldKey) > 0, "1. load runs on the old key, " + vendor.accepted(oldKey) + " calls so far");

        vendor.create(newKey);
        step("2. vendor: new key created, both keys valid");

        Files.writeString(keys.resolve(KEY_FILE), "");
        Thread.sleep(500);
        check(vendor.accepted(newKey) == 0 && statuses.keySet().equals(Set.of(200)),
                "3. an empty key file is ignored, the old key stays in use");

        var slow = CompletableFuture.supplyAsync(() -> call(FakeVendor.SLOW), Thread::startVirtualThread);
        Thread.sleep(300);
        long switched = System.nanoTime();
        replaceKey(newKey);
        await("the new key is used", 10, () -> vendor.accepted(newKey) > 0);
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - switched);
        // Requests that read the old key just before the switch still have to reach the vendor.
        Thread.sleep(500);
        long oldCalls = vendor.accepted(oldKey);
        Thread.sleep(1500);
        check(vendor.accepted(oldKey) == oldCalls,
                "4. key file replaced: new key in use after " + millis + " ms, old key no longer used");

        vendor.revoke(oldKey);
        Thread.sleep(3000);
        int slowStatus = slow.get(10, TimeUnit.SECONDS);
        check(slowStatus == 200, "5. old key revoked; a request started before the switch still finished with 200");

        running.set(false);
        CompletableFuture.allOf(load).get(10, TimeUnit.SECONDS);
        check(statuses.keySet().equals(Set.of(200)) && vendor.rejected() == 0,
                "6. all calls during the rotation: " + statuses + ", rejected by the vendor: " + vendor.rejected()
                        + ", old/new key: " + vendor.accepted(oldKey) + "/" + vendor.accepted(newKey));

        replaceKey(oldKey);
        check(call("ping") == 401, "7. counter-check: switching to a revoked key gives 401, so the vendor does check");
        replaceKey(newKey);
        check(call("ping") == 200, "8. putting the valid key back recovers at once");
        check(gateway.isAlive(), "9. same gateway process throughout, pid " + gateway.pid());
    }

    private Process start(String vendorUrl) throws IOException {
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var builder = new ProcessBuilder(java, "-Xmx256m", "-jar", jar.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        var environment = builder.environment();
        environment.keySet().removeIf(name -> name.startsWith("TRUSTSCF_") || name.startsWith("SPRING_"));
        environment.putAll(Map.of("SERVER_ADDRESS", "127.0.0.1", "SERVER_PORT", Integer.toString(port),
                "TRUSTSCF_LLM_GATEWAY_KEY_DIRECTORY", keys.toString(),
                "TRUSTSCF_LLM_GATEWAY_QWEN_BASE_URL", vendorUrl,
                "TRUSTSCF_LLM_GATEWAY_ROUTES_ENABLED", "false",
                "TRUSTSCF_LLM_GATEWAY_RATE_LIMIT_ENABLED", "false",
                "TRUSTSCF_LLM_GATEWAY_CACHE_ENABLED", "false",
                "TRUSTSCF_LLM_GATEWAY_BILLING_ENABLED", "false"));
        return builder.start();
    }

    /** Rename is atomic: the gateway sees the old file or the new one, never half of it. */
    private void replaceKey(String key) throws IOException {
        Path next = Files.writeString(keys.resolve(".next"), key);
        Files.move(next, keys.resolve(KEY_FILE), StandardCopyOption.ATOMIC_MOVE);
    }

    private int call(String prompt) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .header("X-Caller-Id", "key-rotation-demo")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"model\":\"qwen/demo\",\"messages\":[{\"role\":\"user\",\"content\":\"" + prompt + "\"}]}"))
                .build();
        return send(request);
    }

    private boolean ready() {
        return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(2)).build()) == 200;
    }

    /** The HTTP status, or 0 when the connection failed. */
    private int send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (IOException error) {
            return 0;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return 0;
        }
    }

    private void count(int status) {
        statuses.computeIfAbsent(status, ignored -> new LongAdder()).increment();
    }

    private static void await(String what, int seconds, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("timed out waiting until " + what);
            }
            Thread.sleep(5);
        }
    }

    private static void check(boolean passed, String what) {
        if (!passed) {
            throw new IllegalStateException(what);
        }
        step("PASS " + what);
    }

    private static void step(String message) {
        System.out.println(message);
    }
}
