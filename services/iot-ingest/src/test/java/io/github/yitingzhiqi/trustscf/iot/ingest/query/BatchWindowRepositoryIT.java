package io.github.yitingzhiqi.trustscf.iot.ingest.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.testcontainers.clickhouse.ClickHouseContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The window query against a real ClickHouse, with the table exactly as flink-jobs creates it (T104) and a
 * read-only account set up the way ADR-0008 asks: SELECT on {@code iot_batch_anchor} and nothing else.
 */
@Testcontainers
class BatchWindowRepositoryIT {

    private static final String ADMIN_PASSWORD = "it-admin";
    private static final String RO_USER = "iot_query_ro";
    private static final String RO_PASSWORD = "it-ro";

    @Container
    static final ClickHouseContainer CLICKHOUSE = new ClickHouseContainer("clickhouse/clickhouse-server:26.8.59.11")
            .withDatabaseName("trustscf")
            .withPassword(ADMIN_PASSWORD)
            .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1");

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @BeforeAll
    static void schema() throws Exception {
        admin(Files.readString(Path.of("../../flink-jobs/src/main/resources/clickhouse/iot_batch_anchor.sql")));
        admin("CREATE TABLE secrets (v String) ENGINE = Memory");
        admin("CREATE USER " + RO_USER + " IDENTIFIED BY '" + RO_PASSWORD + "'");
        admin("GRANT SELECT ON trustscf.iot_batch_anchor TO " + RO_USER);
        admin("INSERT INTO iot_batch_anchor (batch_id, window_start, window_end, anchor_key, object_key, merkle_root,"
                + " leaf_count, device_count, duplicate_count, conflicting_duplicate_count, temperature_min,"
                + " temperature_max, temperature_avg, humidity_min, humidity_max, humidity_avg, excursion_count,"
                + " anchor_status, processed_at) VALUES"
                + " ('B-1', '2026-12-09 08:10:00', '2026-12-09 08:20:00', 'IOT:it:B-1:20261209T0810Z', 'k', 'r2',"
                + "  60, 2, 0, 0, 6.5, 9.0, 7.5, 80, 90, 85, 3, 'PENDING', '2026-12-09 08:21:00'),"
                + " ('B-1', '2026-12-09 08:00:00', '2026-12-09 08:10:00', 'IOT:it:B-1:20261209T0800Z', 'k', 'r1',"
                + "  60, 2, 0, 0, 3.0, 5.0, 4.0, 80, 90, 85, 0, 'SUCCEEDED', '2026-12-09 08:11:00'),"
                + " ('B-2', '2026-12-09 08:00:00', '2026-12-09 08:10:00', 'IOT:it:B-2:20261209T0800Z', 'k', 'x',"
                + "  1, 1, 0, 0, 4, 4, 4, 80, 80, 80, 0, 'SUCCEEDED', '2026-12-09 08:11:00')");
        // The same window re-processed after a restart: ReplacingMergeTree keeps the newest processed_at.
        admin("INSERT INTO iot_batch_anchor (batch_id, window_start, window_end, anchor_key, object_key, merkle_root,"
                + " leaf_count, device_count, duplicate_count, conflicting_duplicate_count, temperature_min,"
                + " temperature_max, temperature_avg, humidity_min, humidity_max, humidity_avg, excursion_count,"
                + " anchor_status, processed_at) VALUES"
                + " ('B-1', '2026-12-09 08:10:00', '2026-12-09 08:20:00', 'IOT:it:B-1:20261209T0810Z', 'k', 'r2',"
                + "  60, 2, 0, 0, 6.5, 9.0, 7.5, 80, 90, 85, 3, 'SUCCEEDED', '2026-12-09 09:00:00')");
    }

    private static BatchWindowRepository store(String user, String password) {
        RestClient client = RestClient.builder()
                .baseUrl("http://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123))
                .defaultHeader("X-ClickHouse-User", user)
                .defaultHeader("X-ClickHouse-Key", password)
                .build();
        return new BatchWindowRepository(client, "trustscf");
    }

    @Test
    void readsOneBatchInTimeOrderWithReinsertsCollapsed() {
        List<BatchWindowRepository.Row> windows = store(RO_USER, RO_PASSWORD).windows("B-1", 10);

        assertThat(windows).extracting(BatchWindowRepository.Row::windowStart)
                .containsExactly("2026-12-09 08:00:00.000", "2026-12-09 08:10:00.000");
        BatchWindowRepository.Row second = windows.get(1);
        assertThat(second.anchorStatus()).isEqualTo("SUCCEEDED");
        assertThat(second.leafCount()).isEqualTo(60);
        assertThat(second.temperatureMax()).isEqualTo(9.0);
        assertThat(second.excursionCount()).isEqualTo(3);
        assertThat(second.anchorKey()).isEqualTo("IOT:it:B-1:20261209T0810Z");
        assertThat(second.merkleRoot()).isEqualTo("r2");
    }

    @Test
    void theLimitIsApplied() {
        assertThat(store(RO_USER, RO_PASSWORD).windows("B-1", 1)).hasSize(1);
    }

    @Test
    void aHostileBatchValueIsOnlyEverAValue() {
        assertThat(store(RO_USER, RO_PASSWORD).windows("B-1' OR 1=1 --", 10)).isEmpty();
        assertThat(store(RO_USER, RO_PASSWORD).windows("nobody", 10)).isEmpty();
    }

    @Test
    void theReadOnlyAccountCanReadNothingElseAndWriteNothing() throws Exception {
        assertThat(ro("SELECT count() FROM secrets").statusCode()).isNotEqualTo(200);
        assertThat(ro("SELECT 1 FORMAT TSV").statusCode()).isEqualTo(200);
        assertThat(roPost("INSERT INTO iot_batch_anchor (batch_id) VALUES ('evil')").statusCode()).isNotEqualTo(200);
        assertThatThrownBy(() -> store(RO_USER, "wrong").windows("B-1", 10))
                .isInstanceOf(RestClientResponseException.class);
    }

    private static HttpResponse<String> ro(String sql) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(uri(sql)).header("X-ClickHouse-User", RO_USER)
                .header("X-ClickHouse-Key", RO_PASSWORD).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> roPost(String sql) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(uri(sql)).header("X-ClickHouse-User", RO_USER)
                .header("X-ClickHouse-Key", RO_PASSWORD).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void admin(String sql) throws Exception {
        String auth = Base64.getEncoder().encodeToString(
                (CLICKHOUSE.getUsername() + ":" + ADMIN_PASSWORD).getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(uri(sql))
                .header("Authorization", "Basic " + auth).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    private static URI uri(String sql) {
        return URI.create("http://" + CLICKHOUSE.getHost() + ":" + CLICKHOUSE.getMappedPort(8123)
                + "/?database=trustscf&query=" + URLEncoder.encode(sql, StandardCharsets.UTF_8));
    }
}
