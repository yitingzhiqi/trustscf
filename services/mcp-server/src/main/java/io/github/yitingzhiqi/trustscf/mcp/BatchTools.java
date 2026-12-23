package io.github.yitingzhiqi.trustscf.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.List;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.core.ParameterizedTypeReference;

/** Cold-chain temperature of a shipment batch, from iot-ingest. */
class BatchTools {

    static final int MAX_LISTED = 20;
    private static final DateTimeFormatter WINDOW_ID =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm'Z'").withZone(ZoneOffset.UTC);

    record Window(Instant windowStart, Instant windowEnd, long readings, int deviceCount, double temperatureMin,
            double temperatureMax, double temperatureAvg, long excursionReadings, String anchorStatus) {
    }

    record BatchWindows(List<Window> windows, boolean truncated) {
    }

    record ListedWindow(String windowStart, String windowEnd, long readings, double temperatureMin,
            double temperatureMax, double temperatureAvg, long excursionReadings, String anchorStatus) {
    }

    /**
     * @param truncated     the batch has more windows than were read; the figures cover the first windowCount
     * @param listedWindows at most {@value #MAX_LISTED} windows, those with excursions first
     */
    record BatchTemperature(String batchNo, String coldChainRange, int windowCount, boolean truncated, long readings,
            double temperatureMin, double temperatureMax, long excursionReadings, int excursionWindowCount,
            List<ListedWindow> listedWindows) {
    }

    record Verification(String status, String anchorKey, String recomputedRoot, String onChainRoot, long readings,
            List<String> problems) {
    }

    private final Downstream iot;

    BatchTools(Downstream iot) {
        this.iot = iot;
    }

    @McpTool(name = "get_batch_temperature", generateOutputSchema = true, description = "按发货批次号查询冷链温度汇总：读数条数、最低和最高温度、"
            + "超出 2-8°C 的读数条数与窗口数，并列出最多 20 个窗口（超温的在前）。批次号来自订单的 batchNo。",
            annotations = @McpAnnotations(title = "查询批次温度", readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, openWorldHint = false))
    public BatchTemperature getBatchTemperature(McpTransportContext context,
            @McpToolParam(description = "发货批次号，例如 BATCH-00000") String batchNo) {
        String batch = Arguments.batchNo(batchNo);
        BatchWindows read = iot.get(Caller.from(context), "批次 " + batch + " 的温度",
                new ParameterizedTypeReference<>() { }, "/api/iot/batches/{batch}/windows", batch);
        List<Window> windows = read.windows();
        if (windows.isEmpty()) {
            throw new ToolFailure("没有找到批次 " + batch + " 的温度数据");
        }
        List<ListedWindow> listed = windows.stream()
                .sorted(Comparator.comparing((Window w) -> w.excursionReadings() == 0)
                        .thenComparing(Window::windowStart))
                .limit(MAX_LISTED)
                .map(w -> new ListedWindow(w.windowStart().toString(), w.windowEnd().toString(), w.readings(),
                        w.temperatureMin(), w.temperatureMax(), w.temperatureAvg(), w.excursionReadings(),
                        w.anchorStatus()))
                .toList();
        return new BatchTemperature(batch, "2-8°C", windows.size(), read.truncated(),
                windows.stream().mapToLong(Window::readings).sum(),
                windows.stream().mapToDouble(Window::temperatureMin).min().orElseThrow(),
                windows.stream().mapToDouble(Window::temperatureMax).max().orElseThrow(),
                windows.stream().mapToLong(Window::excursionReadings).sum(),
                (int) windows.stream().filter(w -> w.excursionReadings() > 0).count(), listed);
    }

    @McpTool(name = "verify_batch_window", generateOutputSchema = true, description = "核验一个温度窗口是否被改过：从对象存储取原始读数，重算 Merkle "
            + "Root，与区块链上的存证比对。返回比对状态与发现的问题。", annotations = @McpAnnotations(title = "核验温度窗口",
                    readOnlyHint = true, destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public Verification verifyBatchWindow(McpTransportContext context,
            @McpToolParam(description = "发货批次号") String batchNo,
            @McpToolParam(description = "窗口开始时间，用 get_batch_temperature 返回的 windowStart，"
                    + "例如 2026-12-09T08:00:00Z") String windowStart) {
        String batch = Arguments.batchNo(batchNo);
        String window;
        try {
            window = WINDOW_ID.format(Instant.parse(windowStart.trim()));
        } catch (DateTimeParseException e) {
            throw new ToolFailure("windowStart 应为 ISO-8601 UTC 时间，例如 2026-12-09T08:00:00Z");
        }
        return iot.get(Caller.from(context), "批次 " + batch + " 的窗口 " + window,
                new ParameterizedTypeReference<>() { }, "/api/iot/batches/{batch}/windows/{window}/verification",
                batch, window);
    }
}
