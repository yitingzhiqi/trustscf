package io.github.yitingzhiqi.trustscf.riskagent.tool;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.IotQueryApi;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.IotQueryApi.Window;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.LedgerApi;
import io.github.yitingzhiqi.trustscf.scf.events.BatchNumbers;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * Read-only tools over a shipment batch's cold-chain record: the 10-minute windows flink-jobs aggregates into
 * ClickHouse (T104), read through iot-ingest's query API, and whether each window's Merkle root is what ledger anchored.
 *
 * <p>Both tools summarise in Java so the model gets a few dozen numbers, not hundreds of rows; the windows it
 * needs to cite (excursions, failed checks) are listed, capped at {@value #MAX_LISTED}.
 */
@Component
public class IotTools implements RiskTool {

    /** The cold-chain range the flink job counts excursions against (T104, {@code MerkleBatch}). */
    static final String COLD_CHAIN_RANGE = "2-8°C";
    static final int MAX_LISTED = 20;

    private final IotQueryApi iot;
    private final LedgerApi ledger;
    private final RiskAgentProperties.Iot limits;

    public IotTools(IotQueryApi iot, LedgerApi ledger, RiskAgentProperties properties) {
        this.iot = iot;
        this.ledger = ledger;
        this.limits = properties.iot();
    }

    /** A window with at least one reading outside the range; times are ISO-8601 UTC. */
    public record ExcursionWindow(String windowStart, String windowEnd, double temperatureMin, double temperatureMax,
            long excursionReadings) {
    }

    /**
     * @param truncated           more windows exist than were read; the figures cover the first {@code windowCount}
     * @param maxExcursionReadingsPerWindow the worst of all windows, listed or not: what a per-window policy limit
     *                            applies to (T612)
     * @param excursionWindows    the first {@value #MAX_LISTED} windows with excursions
     * @param anchorStatusCounts  windows by the flink job's anchoring outcome (SUCCEEDED, PENDING, DEAD, ...)
     * @param beforeApproval      what is still to be checked when there are excursions; {@code null} without any
     */
    public record BatchTemperature(String batchNo, String coldChainRange, int windowCount, boolean truncated,
            String firstWindowStart, String lastWindowEnd, long readings, int maxDeviceCount, double temperatureMin,
            double temperatureMax, double temperatureAvg, long excursionReadings, int excursionWindowCount,
            long maxExcursionReadingsPerWindow, List<ExcursionWindow> excursionWindows,
            Map<String, Integer> anchorStatusCounts, String beforeApproval) {
    }

    /** @param status MATCH, MISMATCH (data differs from the chain) or NOT_ANCHORED */
    public record WindowCheck(String windowStart, boolean hasExcursion, String status) {
    }

    /**
     * @param checkedWindows windows compared with the chain, excursion windows first; at most the configured cap
     * @param problems       the first {@value #MAX_LISTED} checked windows whose status is not MATCH
     * @param scope          what a MATCH proves and what it does not
     */
    public record BatchAnchorCheck(String batchNo, int totalWindows, boolean truncated, int checkedWindows,
            int matched, int mismatched, int notAnchored, List<WindowCheck> problems, String scope) {
    }

    static final String SCOPE = "MATCH 表示时序库里该窗口的 Merkle Root 与链上存证一致；它不重算对象存储里的原始读数，"
            + "原始文件是否被改需运行 make iot-batch-verify。";

    /** Next to the numbers, where the model reads it when it matters; the advice parser enforces it. */
    static final String BEFORE_APPROVAL = "有超温读数：先用 askPolicy 查制度允许每个窗口几条，再用 compareWithLimit 比较"
            + " maxExcursionReadingsPerWindow 与这个上限；没有比较过的，系统不接受批准建议。";

    @Tool(name = "getBatchTemperature", description = "按发货批次号查询冷链温度汇总（每 10 分钟一个窗口）：窗口数、"
            + "读数条数、设备数、最低/最高/平均温度、超出 2-8°C 的读数条数与窗口（列出前 20 个）、各窗口存证状态计数。"
            + "批次号可从订单的 batchNo 得到。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public BatchTemperature getBatchTemperature(
            @ToolParam(description = "发货批次号，例如 \"BATCH-20261209-001\"") String batchNo) {
        String batch = batchNo(batchNo);
        Read read = read(batch);
        List<Window> ws = read.windows();

        long readings = 0;
        long excursions = 0;
        long worstWindow = 0;
        int maxDevices = 0;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        double weightedSum = 0;
        List<ExcursionWindow> listed = new ArrayList<>();
        int excursionWindows = 0;
        Map<String, Integer> statuses = new TreeMap<>();
        for (Window w : ws) {
            readings += w.readings();
            excursions += w.excursionReadings();
            worstWindow = Math.max(worstWindow, w.excursionReadings());
            maxDevices = Math.max(maxDevices, w.deviceCount());
            min = Math.min(min, w.temperatureMin());
            max = Math.max(max, w.temperatureMax());
            weightedSum += w.temperatureAvg() * w.readings();
            statuses.merge(w.anchorStatus() == null ? "UNKNOWN" : w.anchorStatus(), 1, Integer::sum);
            if (w.excursionReadings() > 0) {
                excursionWindows++;
                if (listed.size() < MAX_LISTED) {
                    listed.add(new ExcursionWindow(iso(w.windowStart()), iso(w.windowEnd()), w.temperatureMin(),
                            w.temperatureMax(), w.excursionReadings()));
                }
            }
        }
        double avg = readings == 0 ? 0 : round(weightedSum / readings);
        return new BatchTemperature(batch, COLD_CHAIN_RANGE, ws.size(), read.truncated(), iso(ws.getFirst().windowStart()),
                iso(ws.getLast().windowEnd()), readings, maxDevices, min, max, avg, excursions, excursionWindows,
                worstWindow, List.copyOf(listed), statuses, excursions == 0 ? null : BEFORE_APPROVAL);
    }

    @Tool(name = "verifyBatchAnchors", description = "核验一个发货批次的温度数据是否与区块链存证一致：逐个窗口把时序库里"
            + "的 Merkle Root 与链上比对，超温窗口优先，单次最多核验 50 个窗口。返回一致、不一致（数据被改过）、未上链的数量"
            + "和有问题的窗口。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public BatchAnchorCheck verifyBatchAnchors(
            @ToolParam(description = "发货批次号") String batchNo) {
        String batch = batchNo(batchNo);
        Read read = read(batch);

        Set<Window> order = new LinkedHashSet<>();
        read.windows().stream().filter(w -> w.excursionReadings() > 0).forEach(order::add);
        order.addAll(read.windows());

        int checked = 0;
        int matched = 0;
        int mismatched = 0;
        int notAnchored = 0;
        List<WindowCheck> problems = new ArrayList<>();
        for (Window w : order) {
            if (checked == limits.maxVerifiedWindows()) {
                break;
            }
            String status = check(w);
            checked++;
            switch (status) {
                case "MATCH" -> matched++;
                case "MISMATCH" -> mismatched++;
                default -> notAnchored++;
            }
            if (!"MATCH".equals(status) && problems.size() < MAX_LISTED) {
                problems.add(new WindowCheck(iso(w.windowStart()), w.excursionReadings() > 0, status));
            }
        }
        return new BatchAnchorCheck(batch, read.windows().size(), read.truncated(), checked, matched, mismatched,
                notAnchored, List.copyOf(problems), SCOPE);
    }

    private String check(Window w) {
        if (w.anchorKey() == null || w.anchorKey().isBlank() || w.merkleRoot() == null || w.merkleRoot().isBlank()) {
            return "NOT_ANCHORED";
        }
        LedgerApi.VerifyView view = ToolCalls.call("ledger", "anchor " + w.anchorKey(),
                () -> ledger.verify(w.anchorKey(), w.merkleRoot()));
        return view.status() == null ? "NOT_ANCHORED" : view.status();
    }

    private record Read(List<Window> windows, boolean truncated) {
    }

    private Read read(String batch) {
        IotQueryApi.BatchWindows found = ToolCalls.call("iot-ingest", "batch " + batch,
                () -> iot.windows(batch, limits.maxWindows()));
        List<Window> ws = found.windows() == null ? List.of() : found.windows();
        if (ws.isEmpty()) {
            throw new AgentToolException("no temperature data for batch " + batch);
        }
        return new Read(ws, found.truncated());
    }

    private static String batchNo(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (!BatchNumbers.isValid(trimmed)) {
            throw new AgentToolException("batchNo must match " + BatchNumbers.PATTERN);
        }
        return trimmed;
    }

    static String iso(Instant time) {
        return time == null ? null : time.toString();
    }

    private static double round(double value) {
        return Math.round(value * 100) / 100.0;
    }
}
