package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.IotWindowStore;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.LedgerApi;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The IoT tools over a fake ClickHouse HTTP interface and a fake ledger. */
class IotToolsTest {

    private FakeHttp clickhouse;
    private FakeHttp ledger;

    @BeforeEach
    void setUp() {
        clickhouse = new FakeHttp();
        ledger = new FakeHttp();
    }

    @AfterEach
    void tearDown() {
        clickhouse.close();
        ledger.close();
    }

    private IotTools tools(int maxWindows, int maxVerified) {
        var properties = new RiskAgentProperties(null, 6, 1024, List.of(), null, null, null, null, null,
                new RiskAgentProperties.Iot(maxWindows, maxVerified));
        return new IotTools(new IotWindowStore(TestClients.rest(clickhouse), "trustscf_dev"),
                TestClients.proxy(LedgerApi.class, ledger), properties);
    }

    /** One window row as ClickHouse's FORMAT JSON writes it (UInt32 as numbers, times as text). */
    static String row(int minute, int readings, double min, double max, double avg, int excursions, String status) {
        String start = "2026-12-09 08:%02d:00.000".formatted(minute);
        String end = "2026-12-09 08:%02d:00.000".formatted(minute + 10);
        return """
                {"window_start":"%s","window_end":"%s","anchor_key":"IOT:dev:BATCH-001:20261209T08%02dZ",
                 "merkle_root":"%064x","leaf_count":%d,"device_count":2,"temperature_min":%s,"temperature_max":%s,
                 "temperature_avg":%s,"excursion_count":%d,"anchor_status":"%s"}
                """.formatted(start, end, minute, minute + 1, readings, min, max, avg, excursions, status);
    }

    static String result(String... rows) {
        return "{\"meta\":[],\"data\":[" + String.join(",", rows) + "],\"rows\":" + rows.length + "}";
    }

    @Test
    void summarisesTheBatchAndListsExcursionWindows() {
        clickhouse.then(Reply.ok(result(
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
    void theBatchTravelsAsAQueryParameterNeverInsideTheSql() {
        clickhouse.then(Reply.ok(result(row(0, 1, 4, 4, 4, 0, "SUCCEEDED"))));

        tools(2016, 50).getBatchTemperature("BATCH-001");

        FakeHttp.Recorded request = clickhouse.requests().getFirst();
        assertThat(request.method()).isEqualTo("GET"); // ClickHouse runs GET queries read-only
        assertThat(request.param("query")).isEqualTo(IotWindowStore.SQL).contains("{batch:String}", "FINAL")
                .doesNotContain("BATCH-001");
        assertThat(request.param("param_batch")).isEqualTo("BATCH-001");
        assertThat(request.param("param_limit")).isEqualTo("2017");
        assertThat(request.param("database")).isEqualTo("trustscf_dev");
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
        assertThat(clickhouse.requests()).isEmpty();
        assertThat(ledger.requests()).isEmpty();
    }

    @Test
    void anUnknownBatchSaysSo() {
        clickhouse.then(Reply.ok(result()));
        assertThatThrownBy(() -> tools(2016, 50).getBatchTemperature("BATCH-404"))
                .hasMessage("no temperature data for batch BATCH-404");
    }

    @Test
    void moreWindowsThanTheCapAreReportedAsTruncated() {
        clickhouse.then(Reply.ok(result(row(0, 1, 4, 4, 4, 0, "SUCCEEDED"), row(10, 1, 4, 4, 4, 0, "SUCCEEDED"),
                row(20, 1, 4, 4, 4, 0, "SUCCEEDED"))));

        IotTools.BatchTemperature t = tools(2, 50).getBatchTemperature("BATCH-001");

        assertThat(t.windowCount()).isEqualTo(2);
        assertThat(t.truncated()).isTrue();
        assertThat(clickhouse.requests().getFirst().param("param_limit")).isEqualTo("3");
    }

    @Test
    void clickhouseFailuresLeakNothing() {
        clickhouse.then(new Reply(500, "Code: 516. DB::Exception: default: Authentication failed"));
        assertThatThrownBy(() -> tools(2016, 50).getBatchTemperature("BATCH-001"))
                .hasMessage("the IoT store is temporarily unavailable; try later");
        clickhouse.close();
        assertThatThrownBy(() -> tools(2016, 50).getBatchTemperature("BATCH-001"))
                .hasMessage("the IoT store is temporarily unavailable; try later");
    }

    @Test
    void verificationComparesEachWindowRootWithTheChain() {
        clickhouse.then(Reply.ok(result(row(0, 1, 4, 4, 4, 0, "SUCCEEDED"), row(10, 1, 4, 4, 4, 0, "SUCCEEDED"),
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
        clickhouse.then(Reply.ok(result(rows.toArray(String[]::new))));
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
        clickhouse.then(Reply.ok(result(row(0, 1, 4, 4, 4, 0, "SUCCEEDED"))));
        ledger.then(new Reply(503, "{\"detail\":\"chain node 10.0.0.5 unreachable\"}"));
        assertThatThrownBy(() -> tools(2016, 50).verifyBatchAnchors("BATCH-001"))
                .hasMessage("ledger is temporarily unavailable; try later");
    }
}
