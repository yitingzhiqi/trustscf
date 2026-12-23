package io.github.yitingzhiqi.trustscf.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The whole server over HTTP, driven by the official MCP Java client, against stub services. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class McpServerTest {

    static final StubServices SERVICES = new StubServices();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        for (String service : new String[] {"scf-core", "iot-ingest", "reconcile", "ledger", "knowledge"}) {
            registry.add("trustscf.mcp." + service + ".base-url", SERVICES::url);
        }
    }

    @AfterAll
    static void stop() {
        SERVICES.close();
    }

    @LocalServerPort
    int port;

    @BeforeEach
    void setUp() {
        SERVICES.reset();
        SERVICES.answer("/api/scf/orders/41", 200, """
                {"id":"41","orderNo":"PO-1","batchNo":"BATCH-00000","buyerId":"BUYER-0001","supplierId":"SUPPLIER-0001",
                 "sku":"KIWI","quantity":10,"unitPrice":12.50,"currency":"CNY","paymentTermDays":60,"status":"PLACED",
                 "version":3,"shippedAt":null,"createdAt":"2026-12-09T08:00:00Z","updatedAt":"2026-12-09T08:00:00Z"}""");
        String receivable = """
                {"id":"42","receivableNo":"AR-42","orderId":"41","creditorId":"SUPPLIER-0001","debtorId":"BUYER-0001",
                 "amount":125.00,"currency":"CNY","dueDate":"2027-03-01","status":"CONFIRMED","version":2}""";
        SERVICES.answer("/api/scf/receivables/42", 200, receivable);
        SERVICES.answer("/api/scf/orders/41/receipt", 200, "{\"id\":\"43\",\"orderId\":\"41\",\"receivedQuantity\":10,"
                + "\"amount\":125.00,\"receivedAt\":\"2026-12-09T09:00:00Z\",\"receivable\":" + receivable + "}");
        SERVICES.answer("/api/scf/receivables/42/financings/44", 200, """
                {"id":"44","financingNo":"FN-44","receivableId":"42","applicationRef":"REF","amount":100,
                 "status":"REQUESTED","createdAt":"2026-12-09T10:00:00Z","updatedAt":"2026-12-09T10:00:00Z"}""");
        SERVICES.answer("/api/iot/batches/BATCH-00000/windows", 200, "{\"batchId\":\"BATCH-00000\",\"truncated\":false,"
                + "\"windows\":[" + IntStream.range(0, 30).mapToObj(McpServerTest::window)
                        .collect(Collectors.joining(",")) + "]}");
        SERVICES.answer("/api/iot/batches/EMPTY/windows", 200, "{\"batchId\":\"EMPTY\",\"windows\":[],\"truncated\":false}");
        SERVICES.answer("/api/iot/batches/BATCH-00000/windows/20261209T0800Z/verification", 200, """
                {"status":"MATCH","anchorKey":"IOT:k","objectKey":"internal/path","recomputedRoot":"ab","onChainRoot":"ab",
                 "readings":6,"problems":[]}""");
        SERVICES.answer("/api/reconcile/batches/BATCH-00002/runs/latest", 200, """
                {"runId":7,"batchNo":"BATCH-00002","inputFingerprint":"f","documentCount":4,"discrepancyCount":25,
                 "createdAt":"2026-12-09T10:00:00Z","replayed":false,"discrepancies":[%s]}"""
                .formatted(IntStream.rangeClosed(1, 25).mapToObj(i -> """
                        {"id":%d,"seq":%d,"type":"AMOUNT_MISMATCH","orderNo":"O-1","invoiceNo":null,"quantityDiff":null,
                         "amountDiff":"1.00","currency":"CNY","documents":[{"docType":"ORDER","docNo":"O-1",
                         "sourceParty":"BUYER"}]}""".formatted(i, i)).collect(Collectors.joining(","))));
        SERVICES.answer("/api/reconcile/discrepancies/9/arbitration", 200, """
                {"verdict":"TAMPERED","documents":[{"document":{"docType":"ORDER","docNo":"O-1","sourceParty":"BUYER"},
                 "businessKey":"k","recomputedHash":"a","status":"MISMATCH","onChainHash":"b"}]}""");
        SERVICES.answer("/api/knowledge/search", 200, """
                {"hits":[{"rank":1,"chunkId":"c","docId":"policy-1","version":2,"seq":0,"docType":"POLICY","title":"T",
                 "section":"S","text":"超温须复核","rrfScore":0.1}],"reranked":true,"degraded":[],"staleDropped":0}""");
        SERVICES.answer("/api/knowledge/documents/policy-1/versions/2/verification", 200, """
                {"docId":"policy-1","version":2,"anchorKey":"k","status":"MATCH","recordedHash":"a","storedHash":"a",
                 "onChainHash":"a"}""");
        SERVICES.answer("/api/ledger/history/RCV-42", 200, """
                [{"kind":"STATE_CHANGED","hash":null,"from":"CREATED","to":"CONFIRMED","blockNumber":5,
                  "timestamp":"2026-12-09T09:00:00Z"}]""");
    }

    /** Windows 25 and 26 have excursions. */
    private static String window(int i) {
        String start = "2026-12-09T%02d:%02d:00Z".formatted(8 + i / 6, i % 6 * 10);
        boolean warm = i == 25 || i == 26;
        return """
                {"windowStart":"%s","windowEnd":"%s","anchorKey":"k","merkleRoot":"r","readings":6,"deviceCount":3,
                 "temperatureMin":3.0,"temperatureMax":%s,"temperatureAvg":4.0,"excursionReadings":%d,
                 "anchorStatus":"SUCCEEDED"}""".formatted(start, start, warm ? "9.5" : "5.0", warm ? 2 : 0);
    }

    private McpSyncClient client(String caller, String roles) {
        var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port).endpoint("/api/mcp")
                .requestBuilder(HttpRequest.newBuilder()
                        .header("X-Caller-Id", caller).header("X-Caller-Roles", roles)).build();
        McpSyncClient client = McpClient.sync(transport).build();
        client.initialize();
        return client;
    }

    private CallToolResult call(String tool, Map<String, Object> arguments) {
        try (var client = client("BUYER-0001", "BUYER")) {
            // Listing first makes the client check results against each tool's output schema.
            client.listTools();
            return client.callTool(CallToolRequest.builder(tool).arguments(arguments).build());
        }
    }

    private static String text(CallToolResult result) {
        return ((TextContent) result.content().getFirst()).text();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(CallToolResult result) {
        assertThat(result.isError()).as(text(result)).isNotEqualTo(true);
        return (Map<String, Object>) result.structuredContent();
    }

    @Test
    void offersExactlyTheReadOnlyTools() {
        try (var client = client("BUYER-0001", "BUYER")) {
            assertThat(client.getServerInfo().name()).isEqualTo("trustscf");
            assertThat(client.getServerInstructions()).contains("只读");
            var tools = client.listTools().tools();
            assertThat(tools).extracting(t -> t.name()).containsExactlyInAnyOrder("get_order", "get_goods_receipt",
                    "get_receivable", "get_financing", "get_batch_temperature", "verify_batch_window",
                    "get_latest_reconciliation", "arbitrate_discrepancy", "search_documents", "verify_document",
                    "get_ledger_history");
            assertThat(tools).allSatisfy(t -> {
                assertThat(t.annotations().readOnlyHint()).isTrue();
                assertThat(t.annotations().destructiveHint()).isFalse();
                assertThat(t.inputSchema().toString()).doesNotContain("context");
            });
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "get_order|orderId=41|/api/scf/orders/41",
            "get_goods_receipt|orderId=41|/api/scf/orders/41/receipt",
            "get_receivable|receivableId=42|/api/scf/receivables/42",
            "get_financing|receivableId=42;financingId=44|/api/scf/receivables/42/financings/44",
            "get_batch_temperature|batchNo=BATCH-00000|/api/iot/batches/BATCH-00000/windows",
            "verify_batch_window|batchNo=BATCH-00000;windowStart=2026-12-09T08:00:00Z|"
                    + "/api/iot/batches/BATCH-00000/windows/20261209T0800Z/verification",
            "get_latest_reconciliation|batchNo=BATCH-00002|/api/reconcile/batches/BATCH-00002/runs/latest",
            "arbitrate_discrepancy|discrepancyId=9|/api/reconcile/discrepancies/9/arbitration",
            "search_documents|query=超温|/api/knowledge/search",
            "get_ledger_history|businessKey=RCV-42|/api/ledger/history/RCV-42"})
    void everyToolReadsOneEndpointAsTheCaller(String tool, String arguments, String path) {
        Map<String, Object> args = java.util.Arrays.stream(arguments.split(";")).map(a -> a.split("=", 2))
                .collect(Collectors.toMap(a -> a[0], a -> a[1]));

        assertThat(data(call(tool, args))).isNotEmpty();

        assertThat(SERVICES.requests()).singleElement().satisfies(r -> {
            assertThat(r.path()).isEqualTo(path);
            assertThat(r.method()).isEqualTo(tool.equals("search_documents") ? "POST" : "GET");
            assertThat(r.caller()).isEqualTo("BUYER-0001");
            assertThat(r.roles()).isEqualTo("BUYER");
            assertThat(r.requestId()).isNotBlank();
        });
    }

    @Test
    void leavesOutFieldsWithoutAValueAndInternalFields() {
        assertThat(data(call("get_order", Map.of("orderId", "41")))).containsEntry("batchNo", "BATCH-00000")
                .doesNotContainKeys("shippedAt", "version");
        assertThat(data(call("verify_batch_window", Map.of("batchNo", "BATCH-00000", "windowStart",
                "2026-12-09T08:00:00Z")))).containsEntry("status", "MATCH").doesNotContainKey("objectKey");
        assertThat(data(call("verify_document", Map.of("docId", "policy-1", "version", 2))))
                .containsEntry("status", "MATCH");
    }

    @Test
    @SuppressWarnings("unchecked")
    void summarisesTemperatureOverAllWindowsAndListsExcursionsFirst() {
        var batch = data(call("get_batch_temperature", Map.of("batchNo", "BATCH-00000")));
        assertThat(batch).containsEntry("windowCount", 30).containsEntry("excursionWindowCount", 2)
                .containsEntry("temperatureMax", 9.5);
        assertThat(((Number) batch.get("readings")).longValue()).isEqualTo(180);
        assertThat(((Number) batch.get("excursionReadings")).longValue()).isEqualTo(4);
        var listed = (java.util.List<Map<String, Object>>) batch.get("listedWindows");
        assertThat(listed).hasSize(20);
        assertThat(listed.subList(0, 3)).extracting(w -> w.get("windowStart"))
                .containsExactly("2026-12-09T12:10:00Z", "2026-12-09T12:20:00Z", "2026-12-09T08:00:00Z");
    }

    @Test
    void capsTheListedDiscrepanciesButKeepsTheCount() {
        var run = data(call("get_latest_reconciliation", Map.of("batchNo", "BATCH-00002")));
        assertThat(run).containsEntry("discrepancyCount", 25);
        assertThat((java.util.List<?>) run.get("discrepancies")).hasSize(20);
    }

    @Test
    void passesTheSearchFilters() {
        data(call("search_documents", Map.of("query", "超温", "docType", "POLICY", "limit", 3)));
        assertThat(SERVICES.requests().getFirst().body()).contains("\"docType\":\"POLICY\"", "\"topK\":3", "超温");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "401|当前登录身份无权查看应收 42", "403|当前登录身份无权查看应收 42", "404|没有找到应收 42",
            "400|应收 42：参数格式不对", "500|scf-core 暂时不可用，请稍后再试", "503|scf-core 暂时不可用，请稍后再试"})
    void downstreamErrorsBecomeShortMessages(int status, String message) {
        SERVICES.answer("/api/scf/receivables/42", status, "{\"detail\":\"jdbc:mysql://secret-host\"}");
        var result = call("get_receivable", Map.of("receivableId", "42"));
        assertThat(result.isError()).isTrue();
        assertThat(text(result)).isEqualTo(message);
    }

    @Test
    void anUnreadableAnswerIsNotPassedOn() {
        SERVICES.answer("/api/scf/receivables/42", 200, "<html>secret-host</html>");
        assertThat(text(call("get_receivable", Map.of("receivableId", "42")))).isEqualTo("scf-core 暂时不可用，请稍后再试");
    }

    @Test
    void anUnknownBatchIsNotFound() {
        assertThat(text(call("get_batch_temperature", Map.of("batchNo", "EMPTY")))).isEqualTo("没有找到批次 EMPTY 的温度数据");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "get_order|orderId|../receivables/42", "get_order|orderId|0", "get_receivable|receivableId|42?x=1",
            "get_batch_temperature|batchNo|../devices", "get_ledger_history|businessKey|..",
            "get_ledger_history|businessKey|a/b", "arbitrate_discrepancy|discrepancyId|x",
            "search_documents|query|' '"})
    void malformedArgumentsAreRefusedWithoutARequest(String tool, String name, String value) {
        assertThat(call(tool, Map.of(name, value)).isError()).isTrue();
        assertThat(SERVICES.requests()).isEmpty();
    }

    @Test
    void outOfRangeArgumentsAreRefusedWithoutARequest() {
        assertThat(call("search_documents", Map.of("query", "x", "limit", 11)).isError()).isTrue();
        assertThat(call("search_documents", Map.of("query", "x".repeat(501))).isError()).isTrue();
        assertThat(call("verify_document", Map.of("docId", "policy-1", "version", 0)).isError()).isTrue();
        assertThat(call("verify_document", Map.of("docId", "../x", "version", 1)).isError()).isTrue();
        assertThat(call("verify_batch_window", Map.of("batchNo", "B", "windowStart", "yesterday")).isError()).isTrue();
        assertThat(SERVICES.requests()).isEmpty();
    }

    @Test
    void twoClientsNeverShareAnIdentity() {
        try (var buyer = client("BUYER-0001", "BUYER"); var funder = client("FUNDER-0001", "FUNDER")) {
            var order = CallToolRequest.builder("get_order").arguments(Map.of("orderId", "41")).build();
            buyer.callTool(order);
            funder.callTool(order);
            buyer.callTool(order);
        }
        assertThat(SERVICES.requests()).extracting(r -> r.caller() + "/" + r.roles())
                .containsExactly("BUYER-0001/BUYER", "FUNDER-0001/FUNDER", "BUYER-0001/BUYER");
    }

    @Test
    void logsNamesAndTimingButNoArguments(CapturedOutput output) {
        call("search_documents", Map.of("query", "机密条款"));
        assertThat(output.getAll()).contains("mcp tool=search_documents caller=BUYER-0001 outcome=OK")
                .doesNotContain("机密条款");
    }

    // ---- plain HTTP ---------------------------------------------------------------------------

    private HttpResponse<String> post(String body, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/mcp"))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        try (var http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void refusesRequestsThatDidNotComeThroughTheGateway() throws Exception {
        String list = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
        assertThat(post(list).statusCode()).isEqualTo(401);
        assertThat(post(list, "X-Caller-Id", "a b").statusCode()).isEqualTo(401);
        assertThat(post(list, "X-Caller-Id", "BUYER-0001", "X-Caller-Roles", "buyer").statusCode()).isEqualTo(401);
        assertThat(post(list).body()).contains("COMMON.UNAUTHORIZED");
        assertThat(post(list, "X-Caller-Id", "BUYER-0001").statusCode()).isEqualTo(200);
    }

    @Test
    void answersGetWith405SinceThereIsNoServerStream() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var get = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/mcp"))
                    .header("Accept", "text/event-stream").header("X-Caller-Id", "BUYER-0001").build();
            assertThat(http.send(get, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(405);
        }
    }
}
