package io.github.yitingzhiqi.trustscf.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole service on real MySQL 8.4 and SeaweedFS against a {@link FakeLedger}: import, content-addressed
 * storage, anchoring under {@code DOC:<doc>:v<n>}, replay and versioning (also concurrent), ledger outage and
 * catch-up, a refused anchor, and verification of untouched, tampered and deleted originals.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.knowledge.anchoring.poll-interval=200ms",
        "trustscf.knowledge.anchoring.initial-backoff=100ms",
        "trustscf.knowledge.anchoring.max-backoff=500ms"})
@Import(TestContainersConfig.class)
class KnowledgeIT {

    private static final FakeLedger LEDGER = new FakeLedger();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource
    static void ledger(DynamicPropertyRegistry registry) {
        registry.add("trustscf.knowledge.ledger.base-url", LEDGER::baseUrl);
    }

    @AfterAll
    static void stopLedger() {
        LEDGER.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    S3Client s3;

    private RestClient http;
    private String docId;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        docId = "contract-" + UUID.randomUUID().toString().substring(0, 8);
        LEDGER.setDown(false);
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private static String text(int n) {
        return "# 冷链水果采购合同\n\n- 单价：" + n + " 元/吨\n";
    }

    private ResponseEntity<String> post(String doc, String title, String content) {
        return http.post().uri("/api/knowledge/documents/{doc}/versions?title={t}&type=CONTRACT", doc, title)
                .header("Content-Type", "text/markdown; charset=UTF-8")
                .body(content.getBytes(StandardCharsets.UTF_8))
                .retrieve().toEntity(String.class);
    }

    private ResponseEntity<String> get(String path, Object... vars) {
        return http.get().uri(path, vars).retrieve().toEntity(String.class);
    }

    private static JsonNode json(ResponseEntity<String> response) {
        return JSON.readTree(response.getBody());
    }

    private static String sha256(String content) {
        return Digest.sha256(content.getBytes(StandardCharsets.UTF_8)).toHex();
    }

    // ---- import, replay, versions ----------------------------------------------------------------

    @Test
    void importStoresTheOriginalAnchorsItsHashAndReplaysTheSameBytes() {
        var created = post(docId, "采购合同", text(1));
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(created.getHeaders().getLocation()).hasToString("/api/knowledge/documents/" + docId + "/versions/1");
        JsonNode v1 = json(created);
        assertThat(v1.path("version").asInt()).isEqualTo(1);
        assertThat(v1.path("created").asBoolean()).isTrue();
        assertThat(v1.path("contentHash").asString()).isEqualTo(sha256(text(1)));
        assertThat(v1.path("anchorKey").asString()).isEqualTo("DOC:" + docId + ":v1");
        assertThat(v1.path("anchorStatus").asString()).isEqualTo("SUBMITTED");
        assertThat(v1.path("ledgerMessageId").isNumber()).isTrue();
        assertThat(LEDGER.anchored("DOC:" + docId + ":v1")).isEqualTo(sha256(text(1)));

        var content = http.get().uri("/api/knowledge/documents/{d}/versions/1/content", docId)
                .retrieve().toEntity(byte[].class);
        assertThat(content.getStatusCode().value()).isEqualTo(200);
        assertThat(new String(content.getBody(), StandardCharsets.UTF_8)).isEqualTo(text(1));
        assertThat(content.getHeaders().getContentType()).hasToString("text/markdown;charset=UTF-8");
        assertThat(content.getHeaders().getFirst("X-Content-SHA256")).isEqualTo(sha256(text(1)));

        int anchorCalls = LEDGER.anchorCalls();
        var replay = post(docId, "另一个标题也算重放", text(1));
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(json(replay).path("created").asBoolean()).isFalse();
        assertThat(json(replay).path("version").asInt()).isEqualTo(1);
        assertThat(json(replay).path("title").asString()).isEqualTo("采购合同");
        assertThat(LEDGER.anchorCalls()).as("a replay does not anchor again").isEqualTo(anchorCalls);
    }

    @Test
    void changedContentBecomesTheNextVersionUnderItsOwnKey() {
        assertThat(post(docId, "采购合同", text(1)).getStatusCode().value()).isEqualTo(201);
        var v2 = post(docId, "采购合同（修订版）", text(2));
        assertThat(v2.getStatusCode().value()).isEqualTo(201);
        assertThat(json(v2).path("version").asInt()).isEqualTo(2);
        assertThat(LEDGER.anchored("DOC:" + docId + ":v2")).isEqualTo(sha256(text(2)));
        // Importing the first content again is a replay of v1, not a v3.
        assertThat(json(post(docId, "采购合同", text(1))).path("version").asInt()).isEqualTo(1);

        JsonNode doc = json(get("/api/knowledge/documents/{d}", docId));
        assertThat(doc.path("latestVersion").asInt()).isEqualTo(2);
        assertThat(doc.path("versions")).hasSize(2);
        assertThat(get("/api/knowledge/documents/{d}/versions/3", docId).getStatusCode().value()).isEqualTo(404);
        assertThat(json(get("/api/knowledge/documents/{d}/versions/3", docId)).path("code").asString())
                .isEqualTo("KNOWLEDGE.VERSION_NOT_FOUND");
        assertThat(json(get("/api/knowledge/documents/{d}", "contract-none")).path("code").asString())
                .isEqualTo("KNOWLEDGE.DOCUMENT_NOT_FOUND");
    }

    @Test
    void concurrentImportsOfTheSameBytesStoreOneVersion() throws Exception {
        List<ResponseEntity<String>> responses = concurrently(8, i -> post(docId, "采购合同", text(7)));
        assertThat(responses).allSatisfy(r -> assertThat(json(r).path("version").asInt()).isEqualTo(1));
        assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 201)).hasSize(1);
        assertThat(responses.stream().filter(r -> r.getStatusCode().value() == 200)).hasSize(7);
        assertThat(json(get("/api/knowledge/documents/{d}", docId)).path("versions")).hasSize(1);
    }

    @Test
    void concurrentImportsOfDifferentContentsGetConsecutiveVersions() throws Exception {
        List<ResponseEntity<String>> responses = concurrently(4, i -> post(docId, "采购合同", text(100 + i)));
        assertThat(responses).allSatisfy(r -> assertThat(r.getStatusCode().value()).isEqualTo(201));
        assertThat(responses.stream().map(r -> json(r).path("version").asInt()))
                .containsExactlyInAnyOrder(1, 2, 3, 4);
    }

    // ---- anchoring -------------------------------------------------------------------------------

    @Test
    void aLedgerOutageLeavesTheVersionPendingUntilTheDispatcherHandsItOver() {
        LEDGER.setDown(true);
        var created = post(docId, "采购合同", text(3));
        assertThat(created.getStatusCode().value()).as("the import itself does not need the ledger").isEqualTo(201);
        assertThat(json(created).path("anchorStatus").asString()).isEqualTo("PENDING");
        assertThat(json(created).path("anchorError").asString()).isEqualTo("LEDGER_UNAVAILABLE");
        assertThat(json(created).path("anchorAttempts").asInt()).isEqualTo(1);
        assertThat(LEDGER.anchored("DOC:" + docId + ":v1")).isNull();

        // Verification needs the ledger: 503, never a guess.
        var verify = get("/api/knowledge/documents/{d}/versions/1/verification", docId);
        assertThat(verify.getStatusCode().value()).isEqualTo(503);
        assertThat(json(verify).path("code").asString()).isEqualTo("KNOWLEDGE.LEDGER_UNAVAILABLE");

        LEDGER.setDown(false);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(
                json(get("/api/knowledge/documents/{d}/versions/1", docId)).path("anchorStatus").asString())
                .isEqualTo("SUBMITTED"));
        assertThat(LEDGER.anchored("DOC:" + docId + ":v1")).isEqualTo(sha256(text(3)));
        assertThat(json(get("/api/knowledge/documents/{d}/versions/1/verification", docId)).path("status").asString())
                .isEqualTo("MATCH");
    }

    @Test
    void anAnchorTheLedgerRefusesIsMarkedRejectedWithItsCode() {
        LEDGER.anchor("DOC:" + docId + ":v1", sha256("something else"));
        var created = post(docId, "采购合同", text(4));
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(json(created).path("anchorStatus").asString()).isEqualTo("REJECTED");
        assertThat(json(created).path("anchorError").asString()).isEqualTo("LEDGER.HASH_CONFLICT");
        // The chain holds another hash under this key: verification says so.
        assertThat(json(get("/api/knowledge/documents/{d}/versions/1/verification", docId)).path("status").asString())
                .isEqualTo("MISMATCH");
    }

    // ---- verification ----------------------------------------------------------------------------

    @Test
    void verificationDetectsATamperedAndADeletedOriginal() {
        JsonNode v1 = json(post(docId, "采购合同", text(5)));
        String objectKey = "documents/" + docId + "/" + v1.path("contentHash").asString();

        JsonNode ok = json(get("/api/knowledge/documents/{d}/versions/1/verification", docId));
        assertThat(ok.path("status").asString()).isEqualTo("MATCH");
        assertThat(ok.path("storedHash").asString()).isEqualTo(sha256(text(5)));
        assertThat(ok.path("onChainHash").asString()).isEqualTo(sha256(text(5)));

        // Someone with write access to the bucket changes the original in place.
        String forged = text(5).replace("5 元/吨", "50 元/吨");
        s3.putObject(b -> b.bucket("trustscf-knowledge").key(objectKey),
                RequestBody.fromString(forged, StandardCharsets.UTF_8));
        JsonNode tampered = json(get("/api/knowledge/documents/{d}/versions/1/verification", docId));
        assertThat(tampered.path("status").asString()).isEqualTo("MISMATCH");
        assertThat(tampered.path("storedHash").asString()).isEqualTo(sha256(forged));
        assertThat(tampered.path("recordedHash").asString()).isEqualTo(sha256(text(5)));
        assertThat(tampered.path("onChainHash").asString()).isEqualTo(sha256(text(5)));

        s3.deleteObject(b -> b.bucket("trustscf-knowledge").key(objectKey));
        JsonNode missing = json(get("/api/knowledge/documents/{d}/versions/1/verification", docId));
        assertThat(missing.path("status").asString()).isEqualTo("ORIGINAL_MISSING");
        assertThat(missing.path("storedHash").isNull()).isTrue();
    }

    @Test
    void oversizedAndUnsupportedDocumentsAreRefusedBeforeAnythingIsStored() {
        String big = "x".repeat(1024 * 1024 + 1);
        var tooLarge = post(docId, "大文件", big);
        assertThat(tooLarge.getStatusCode().value()).isEqualTo(413);
        assertThat(json(tooLarge).path("code").asString()).isEqualTo("KNOWLEDGE.DOCUMENT_TOO_LARGE");

        var pdf = http.post().uri("/api/knowledge/documents/{doc}/versions?title=t", docId)
                .header("Content-Type", "application/pdf").body(new byte[] {1, 2, 3})
                .retrieve().toEntity(String.class);
        assertThat(pdf.getStatusCode().value()).isEqualTo(415);
        assertThat(get("/api/knowledge/documents/{d}", docId).getStatusCode().value()).isEqualTo(404);
    }

    // ---- concurrency helper ----------------------------------------------------------------------

    private interface Call {
        ResponseEntity<String> run(int i);
    }

    private static List<ResponseEntity<String>> concurrently(int n, Call call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            var start = new CountDownLatch(1);
            var futures = new ArrayList<Future<ResponseEntity<String>>>();
            for (int i = 0; i < n; i++) {
                int index = i;
                Callable<ResponseEntity<String>> task = () -> {
                    start.await();
                    return call.run(index);
                };
                futures.add(pool.submit(task));
            }
            start.countDown();
            var results = new ArrayList<ResponseEntity<String>>();
            for (var f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
