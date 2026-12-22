package io.github.yitingzhiqi.trustscf.iot.ingest.query;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.iot.api.IotTopics;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

/**
 * {@code GET /api/iot/batches/{batchId}/windows}: the 10-minute windows of one shipment batch as flink-jobs
 * aggregated and anchored them (T104). Read-only; service-to-service (the risk agent, T302). gateway-edge has
 * no route to it.
 */
@Tag(name = "Batches", description = "Temperature windows of a shipment batch")
@RestController
@RequestMapping("/api/iot/batches")
class BatchWindowController {

    /** Ten-minute windows: two weeks. */
    static final int MAX_LIMIT = 2016;

    /**
     * @param anchorKey     ledger business key of the window's Merkle root
     * @param merkleRoot    hex SHA-256 root over the window's readings
     * @param anchorStatus  the flink job's anchoring outcome: SUCCEEDED, PENDING, DEAD, CONFLICT, REJECTED
     */
    record WindowView(Instant windowStart, Instant windowEnd, String anchorKey, String merkleRoot, long readings,
            int deviceCount, double temperatureMin, double temperatureMax, double temperatureAvg,
            long excursionReadings, String anchorStatus) {

        static WindowView of(BatchWindowRepository.Row r) {
            return new WindowView(instant(r.windowStart()), instant(r.windowEnd()), r.anchorKey(), r.merkleRoot(),
                    r.leafCount(), r.deviceCount(), r.temperatureMin(), r.temperatureMax(), r.temperatureAvg(),
                    r.excursionCount(), r.anchorStatus());
        }
    }

    /** @param truncated the batch has more windows than {@code limit}; these are the first ones */
    record BatchWindowsView(String batchId, List<WindowView> windows, boolean truncated) {
    }

    private final BatchWindowRepository repository;

    BatchWindowController(BatchWindowRepository repository) {
        this.repository = repository;
    }

    @Operation(summary = "List the temperature windows of a batch", description = "Oldest first.")
    @ApiResponse(responseCode = "200", description = "The windows; empty for an unknown batch")
    @ApiResponse(responseCode = "400", description = "Malformed batch id or limit")
    @ApiResponse(responseCode = "503", description = "The time-series store cannot be reached; retry later")
    @GetMapping("/{batchId}/windows")
    BatchWindowsView windows(@PathVariable String batchId, @RequestParam(defaultValue = "2016") int limit) {
        if (!IotTopics.isValidId(batchId)) {
            throw new BusinessException(QueryErrorCode.INVALID_BATCH_ID);
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BusinessException(QueryErrorCode.INVALID_LIMIT);
        }
        List<BatchWindowRepository.Row> rows;
        try {
            rows = repository.windows(batchId, limit + 1);
        } catch (RestClientException | IllegalStateException e) {
            throw new BusinessException(QueryErrorCode.QUERY_UNAVAILABLE, QueryErrorCode.QUERY_UNAVAILABLE.defaultMessage(), e);
        }
        boolean truncated = rows.size() > limit;
        List<WindowView> views = (truncated ? rows.subList(0, limit) : rows).stream().map(WindowView::of).toList();
        return new BatchWindowsView(batchId, views, truncated);
    }

    /** {@code 2026-12-09 08:00:00.000} (ClickHouse DateTime64 text, UTC). */
    static Instant instant(String clickhouseTime) {
        return Instant.parse(clickhouseTime.replace(' ', 'T') + "Z");
    }
}
