package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.IotQueryApi;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.LedgerApi;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The IoT tools over a fake iot-ingest query API and a fake ledger. */
class IotToolsTest {

    private FakeHttp iot;
    private FakeHttp ledger;

    @BeforeEach
    void setUp() {
        iot = new FakeHttp();
        ledger = new FakeHttp();
    }

    @AfterEach
    void tearDown() {
        iot.close();
        ledger.close();
    }

    private IotTools tools(int maxWindows, int maxVerified) {
        var properties = new RiskAgentProperties(null, 6, 1024, null, null, List.of(), null, null, null, null, null,
                new RiskAgentProperties.Iot(maxWindows, maxVerified), null);
        return new IotTools(TestClients.proxy(IotQueryApi.class, iot),
                TestClients.proxy(LedgerApi.class, ledger), properties);
    }

    /** One window as iot-ingest's {@code GET /api/iot/batches/{id}/windows} returns it. */
    static String row(int minute, int readings, double min, double max, double avg, int excursions, String status) {
        String start = "2026-12-09T08:%02d:00Z".formatted(minute);
        String end = "2026-12-09T08:%02d:00Z".formatted(minute + 10);
        return """
                {"windowStart":"%s","windowEnd":"%s","anchorKey":"IOT:dev:BATCH-001:20261209T08%02dZ",
                 "merkleRoot":"%064x","readings":%d,"deviceCount":2,"temperatureMin":%s,"temperatureMax":%s,
                 "temperatureAvg":%s,"excursionReadings":%d,"anchorStatus":"%s"}
                """.formatted(start, end, minute, minute + 1, readings, min, max, avg, excursions, status);
    }

    static String result(String... rows) {
        return result(false, rows);
    }

    static String result(boolean truncated, String... rows) {
        return "{\"batchId\":\"BATCH-001\",\"truncated\":" + truncated + ",\"windows\":["
                + String.join(",", rows) + "]}";
    }

    @Test
    void summarisesTheBatchAndListsExcursionWindows() {
        iot.then(Reply.ok(result(
                row(0, 100, 3.0, 5.0, 4.0, 0, "SUCCEEDED"),
                row(10, 100, 6.0, 9.5, 7.0, 4, "SUCCEEDED"),
                row(20, 50, 2.5, 4.0, 3.0, 0, "PENDING"))));

        IotTools.BatchTemperature t = tools(2016, 50).getBatchTemperature(" BATCH-001 ");

        assertThat(t.windowCount()).isEqualTo(3);
        assertThat(t.truncated()).isFalse();
        assertThat(t.readings()).isEqualTo(250);
        assertThat(t.temperatureMin()).isEqualTo(2.5);
        assertThat(t.temperatureMax()).isEqualTo(9.5);
        assertThat(t.temperatureAvg()).isEqualTo(5.0); // (400 + 700 + 150) / 250, weighted by readings
        assertThat(t.excursionReadings()).isEqualTo(4);
        assertThat(t.excursionWindowCount()).isEqualTo(1);
        assertThat(t.maxExcursionReadingsPerWindow()).isEqualTo(4);
        assertThat(t.beforeApproval()).contains("compareWithLimit");
        assertThat(t.excursionWindows()).singleElement().satisfies(w -> {
            assertThat(w.windowStart()).isEqualTo("2026-12-09T08:10:00Z");
            assertThat(w.windowEnd()).isEqualTo("2026-12-09T08:20:00Z");
            assertThat(w.temperatureMax()).isEqualTo(9.5);
        });
        assertThat(t.firstWindowStart()).isEqualTo("2026-12-09T08:00:00Z");
        assertThat(t.lastWindowEnd()).isEqualTo("2026-12-09T08:30:00Z");
        assertThat(t.anchorStatusCounts()).isEqualTo(Map.of("PENDING", 1, "SUCCEEDED", 2));
        assertThat(t.coldChainRange()).isEqualTo("2-8°C");
    }

    @Test
    void asksIotIngestForTheBatchWithTheConfiguredCap() {
        iot.then(Reply.ok(result(row(0, 1, 4, 4, 4, 0, "SUCCEEDED"))));

        tools(2016, 50).getBatchTemperature("BATCH-001");

        FakeHttp.Recorded request = iot.requests().getFirst();
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/api/iot/batches/BATCH-001/windows");
        assertThat(request.param("limit")).isEqualTo("2016");
    }

    @Test
    void aBatchNumberThatCouldEscapeIsRefusedBeforeAnyQuery() {
        IotTools tools = tools(2016, 50);
        for (String bad : new String[] {"", "x' OR 1=1 --", "a}b", "-lead", "a".repeat(41), "BATCH 1"}) {
            assertThatThrownBy(() -> tools.getBatchTemperature(bad)).isInstanceOf(AgentToolException.class)
                    .hasMessageStartingWith("batchNo must match");
            assertThatThrownBy(() -> tools.verifyBatchAnchors(bad)).isInstanceOf(AgentToolException.class);
        }
        assertThatThrownBy(() -> tools.getBatchTemperature(null)).isInstanceOf(AgentToolException.class);
        assertThat(iot.requests()).isEmpty();
        assertThat(ledger.requests()).isEmpty();
    }

    @Test
    void anUnknownBatchSaysSo() {
        iot.then(Reply.ok(result()));
        assertThatThrownBy(() -> tools(2016, 50).getBatchTemperature("BATCH-404"))
                .hasMessage("no temperature data for batch BATCH-404");
    }

    @Test
    void aTruncatedBatchIsReportedAsTruncated() {
        iot.then(Reply.ok(result(true, row(0, 1, 4, 4, 4, 0, "SUCCEEDED"), row(10, 1, 4, 4, 4, 0, "SUCCEEDED"))));

        IotTools.BatchTemperature t = tools(2, 50).getBatchTemperature("BATCH-001");

        assertThat(t.windowCount()).isEqualTo(2);
        assertThat(t.truncated()).isTrue();
        assertThat(iot.requests().getFirst().param("limit")).isEqualTo("2");
    }

    @Test
    void iotIngestFailuresLeakNothing() {
        iot.then(new Reply(503, "{\"code\":\"IOT.QUERY_UNAVAILABLE\",\"detail\":\"clickhouse:8123\"}"));
        assertThatThrownBy(() -> tools(2016, 50).getBatchTemperature("BATCH-001"))
                .hasMessage("iot-ingest is temporarily unavailable; try later");
        iot.close();
        assertThatThrownBy(() -> tools(2016, 50).getBatchTemperature("BATCH-001"))
                .hasMessage("iot-ingest is temporarily unavailable; try later");
    }

    @Test
    void verificationComparesEachWindowRootWithTheChain() {
        iot.then(Reply.ok(result(row(0, 1, 4, 4, 4, 0, "SUCCEEDED"), row(10, 1, 4, 4, 4, 0, "SUCCEEDED"),
                row(20, 1, 4, 4, 4, 0, "PENDING"))));
        ledger.always(r -> {
            String status = r.path().endsWith("0810Z/verification") ? "MISMATCH"
                    : r.path().endsWith("0820Z/verification") ? "NOT_ANCHORED" : "MATCH";
            return Reply.ok("{\"status\":\"" + status + "\",\"onChainHash\":null}");
        });

        IotTools.BatchAnchorCheck check = tools(2016, 50).verifyBatchAnchors("BATCH-001");

        assertThat(check.totalWindows()).isEqualTo(3);
        assertThat(check.checkedWindows()).isEqualTo(3);
        assertThat(check.matched()).isEqualTo(1);
        assertThat(check.mismatched()).isEqualTo(1);
        assertThat(check.notAnchored()).isEqualTo(1);
        assertThat(check.problems()).extracting(IotTools.WindowCheck::windowStart, IotTools.WindowCheck::status)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("2026-12-09T08:10:00Z", "MISMATCH"),
                        org.assertj.core.groups.Tuple.tuple("2026-12-09T08:20:00Z", "NOT_ANCHORED"));
        assertThat(check.scope()).contains("make iot-batch-verify");
        FakeHttp.Recorded first = ledger.requests().getFirst();
        assertThat(first.path()).isEqualTo("/api/ledger/anchors/IOT:dev:BATCH-001:20261209T0800Z/verification");
        assertThat(first.param("hash")).isEqualTo("%064x".formatted(1));
    }

    @Test
    void excursionWindowsAreVerifiedFirstWithinTheCap() {
        List<String> rows = new ArrayList<>();
        for (int m = 0; m < 50; m += 10) {
            rows.add(row(m, 1, 4, m == 40 ? 9 : 4, 4, m == 40 ? 1 : 0, "SUCCEEDED"));
        }
        iot.then(Reply.ok(result(rows.toArray(String[]::new))));
        ledger.always(r -> Reply.ok("{\"status\":\"MATCH\"}"));

        IotTools.BatchAnchorCheck check = tools(2016, 2).verifyBatchAnchors("BATCH-001");

        assertThat(check.totalWindows()).isEqualTo(5);
        assertThat(check.checkedWindows()).isEqualTo(2);
        assertThat(ledger.requests().stream().map(FakeHttp.Recorded::path).collect(Collectors.toList()))
                .containsExactly("/api/ledger/anchors/IOT:dev:BATCH-001:20261209T0840Z/verification",
                        "/api/ledger/anchors/IOT:dev:BATCH-001:20261209T0800Z/verification");
    }

    @Test
    void ledgerDownIsTemporary() {
        iot.then(Reply.ok(result(row(0, 1, 4, 4, 4, 0, "SUCCEEDED"))));
        ledger.then(new Reply(503, "{\"detail\":\"chain node 10.0.0.5 unreachable\"}"));
        assertThatThrownBy(() -> tools(2016, 50).verifyBatchAnchors("BATCH-001"))
                .hasMessage("ledger is temporarily unavailable; try later");
    }
}
