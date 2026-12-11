package io.github.yitingzhiqi.trustscf.iot.ingest.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

/** The batch-window endpoint over a mocked ClickHouse HTTP interface. */
class BatchWindowControllerTest {

    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://clickhouse:8123")
            .defaultHeader("X-ClickHouse-User", "iot_query_ro");
    private final MockRestServiceServer clickhouse = MockRestServiceServer.bindTo(builder).build();
    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new BatchWindowController(new BatchWindowRepository(builder.build(), "trustscf")))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    static String row(int minute, int excursions) {
        return """
                {"window_start":"2026-12-09 08:%02d:00.000","window_end":"2026-12-09 08:%02d:00.000",
                 "anchor_key":"IOT:dev:B-1:20261209T08%02dZ","merkle_root":"ab","leaf_count":"60","device_count":2,
                 "temperature_min":3.5,"temperature_max":9.25,"temperature_avg":5,"excursion_count":%d,
                 "anchor_status":"SUCCEEDED"}
                """.formatted(minute, minute + 10, minute, excursions);
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Test
    void returnsTheWindowsWithIsoTimesAndTheBatchOnlyAsAParameter() throws Exception {
        clickhouse.expect(method(HttpMethod.GET))
                .andExpect(header("X-ClickHouse-User", "iot_query_ro"))
                .andExpect(queryParam("param_batch", "B-1"))
                .andExpect(queryParam("param_limit", "3"))
                .andExpect(queryParam("database", "trustscf"))
                .andExpect(queryParam("query", encoded(BatchWindowRepository.SQL)))
                .andRespond(withSuccess("{\"data\":[" + row(0, 0) + "," + row(10, 4) + "]}",
                        MediaType.APPLICATION_JSON));

        mvc.perform(get("/api/iot/batches/B-1/windows").param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.batchId").value("B-1"))
                .andExpect(jsonPath("$.truncated").value(false))
                .andExpect(jsonPath("$.windows.length()").value(2))
                .andExpect(jsonPath("$.windows[1].windowStart").value("2026-12-09T08:10:00Z"))
                .andExpect(jsonPath("$.windows[1].readings").value(60))
                .andExpect(jsonPath("$.windows[1].excursionReadings").value(4))
                .andExpect(jsonPath("$.windows[1].anchorKey").value("IOT:dev:B-1:20261209T0810Z"));
        clickhouse.verify();
        assertThat(BatchWindowRepository.SQL).contains("{batch:String}", "FINAL").doesNotContain("B-1");
    }

    @Test
    void moreRowsThanTheLimitAreMarkedTruncated() throws Exception {
        clickhouse.expect(queryParam("param_limit", "2")).andRespond(withSuccess(
                "{\"data\":[" + row(0, 0) + "," + row(10, 0) + "]}", MediaType.APPLICATION_JSON));

        mvc.perform(get("/api/iot/batches/B-1/windows").param("limit", "1"))
                .andExpect(jsonPath("$.truncated").value(true))
                .andExpect(jsonPath("$.windows.length()").value(1));
    }

    @Test
    void anUnknownBatchHasNoWindows() throws Exception {
        clickhouse.expect(method(HttpMethod.GET)).andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));

        mvc.perform(get("/api/iot/batches/NOPE/windows"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.windows").isEmpty());
    }

    @Test
    void badInputNeverReachesClickhouse() throws Exception {
        mvc.perform(get("/api/iot/batches/B 1'--/windows")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IOT.INVALID_BATCH_ID"));
        mvc.perform(get("/api/iot/batches/" + "a".repeat(65) + "/windows")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/iot/batches/B-1/windows").param("limit", "0")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IOT.INVALID_LIMIT"));
        mvc.perform(get("/api/iot/batches/B-1/windows").param("limit", "2017")).andExpect(status().isBadRequest());
        clickhouse.verify();
    }

    @Test
    void clickhouseFailureIs503WithoutItsDetails() throws Exception {
        clickhouse.expect(method(HttpMethod.GET)).andRespond(withServerError()
                .body("Code: 516. DB::Exception: iot_query_ro: Authentication failed"));

        mvc.perform(get("/api/iot/batches/B-1/windows"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("IOT.QUERY_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value(Matchers.not(Matchers.containsString("Authentication"))));
    }

    @Test
    void withoutAClickhouseUrlTheQueryIs503AndIngestionIsUnaffected() throws Exception {
        var unconfigured = new QueryConfiguration().batchWindowRepository(
                new IotQueryProperties(" ", "trustscf", "iot_query_ro", null, Duration.ofSeconds(1), Duration.ofSeconds(1)));
        MockMvc bare = MockMvcBuilders.standaloneSetup(new BatchWindowController(unconfigured))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        bare.perform(get("/api/iot/batches/B-1/windows"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("IOT.QUERY_UNAVAILABLE"));
    }

    @Test
    void thePasswordStaysOutOfToString() {
        assertThat(new IotQueryProperties("http://ch:8123", "trustscf", "u", "s3cret", Duration.ZERO, Duration.ZERO)
                .toString()).doesNotContain("s3cret");
    }
}
