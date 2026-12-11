package io.github.yitingzhiqi.trustscf.riskagent.downstream;

import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;

/**
 * iot-ingest's batch-window query (T302): the 10-minute windows flink-jobs aggregated and anchored (T104).
 * iot-ingest reads ClickHouse with its own read-only account; the agent never touches ClickHouse (ADR-0008).
 */
public interface IotQueryApi {

    record Window(Instant windowStart, Instant windowEnd, String anchorKey, String merkleRoot, long readings,
            int deviceCount, double temperatureMin, double temperatureMax, double temperatureAvg,
            long excursionReadings, String anchorStatus) {
    }

    record BatchWindows(String batchId, List<Window> windows, boolean truncated) {
    }

    @GetExchange("/api/iot/batches/{batchId}/windows")
    BatchWindows windows(@PathVariable String batchId, @RequestParam("limit") int limit);
}
