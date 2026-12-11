package io.github.yitingzhiqi.trustscf.iot.ingest.query;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestClient;

/**
 * Reads the per-window rows flink-jobs writes to ClickHouse table {@code iot_batch_anchor} (T104), through
 * ClickHouse's HTTP interface. iot-ingest is the IoT domain's API, so other services (the risk agent, T302)
 * ask it instead of reading ClickHouse themselves (ADR-0008, T302 addendum).
 *
 * <ul>
 *   <li>The batch id is a query parameter ({@code {batch:String}}), never spliced into the SQL.</li>
 *   <li>Requests are GET, which ClickHouse runs read-only whatever the account may do; the account itself
 *       should only have SELECT on this table.</li>
 *   <li>{@code FINAL} collapses the re-inserts of the {@code ReplacingMergeTree}, so a window re-processed after
 *       a Flink restart is counted once.</li>
 * </ul>
 */
public class BatchWindowRepository {

    public static final String SQL = """
            SELECT window_start, window_end, anchor_key, merkle_root, leaf_count, device_count,
                   temperature_min, temperature_max, temperature_avg, excursion_count, anchor_status
            FROM iot_batch_anchor FINAL
            WHERE batch_id = {batch:String}
            ORDER BY window_start
            LIMIT {limit:UInt32}
            FORMAT JSON""";

    /** One 10-minute window of a batch; times are ClickHouse text in UTC ({@code 2026-12-09 08:00:00.000}). */
    public record Row(@JsonProperty("window_start") String windowStart,
            @JsonProperty("window_end") String windowEnd,
            @JsonProperty("anchor_key") String anchorKey,
            @JsonProperty("merkle_root") String merkleRoot,
            @JsonProperty("leaf_count") long leafCount,
            @JsonProperty("device_count") int deviceCount,
            @JsonProperty("temperature_min") double temperatureMin,
            @JsonProperty("temperature_max") double temperatureMax,
            @JsonProperty("temperature_avg") double temperatureAvg,
            @JsonProperty("excursion_count") long excursionCount,
            @JsonProperty("anchor_status") String anchorStatus) {
    }

    private record Result(List<Row> data) {
    }

    private final RestClient client;
    private final String database;

    public BatchWindowRepository(RestClient client, String database) {
        this.client = client;
        this.database = database;
    }

    /** Up to {@code limit} windows of the batch in time order; empty when ClickHouse has none. */
    public List<Row> windows(String batchId, int limit) {
        Result result = client.get()
                .uri(b -> b.path("/")
                        .queryParam("database", "{db}")
                        .queryParam("query", "{sql}")
                        .queryParam("param_batch", "{batch}")
                        .queryParam("param_limit", "{limit}")
                        .build(database, SQL, batchId, limit))
                .retrieve()
                .body(new ParameterizedTypeReference<Result>() { });
        return result == null || result.data() == null ? List.of() : result.data();
    }
}
