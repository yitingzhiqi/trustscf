package io.github.yitingzhiqi.trustscf.iot.ingest.query;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code trustscf.iot.query.*}: where the batch-window query reads ClickHouse (T302). Optional: without a base
 * URL iot-ingest still ingests, and the query answers 503.
 *
 * @param clickhouseUrl ClickHouse HTTP interface, e.g. {@code http://clickhouse:8123}
 * @param database      database holding the flink-jobs tables
 * @param username      read-only account with SELECT on {@code iot_batch_anchor} only
 * @param password      its password, from the environment only
 */
@ConfigurationProperties("trustscf.iot.query")
public record IotQueryProperties(String clickhouseUrl, @DefaultValue("trustscf") String database,
        @DefaultValue("iot_query_ro") String username, String password,
        @DefaultValue("2s") Duration connectTimeout, @DefaultValue("10s") Duration readTimeout) {

    @Override
    public String toString() {
        // Never print the password (AGENTS.md section 7).
        return "IotQueryProperties[clickhouseUrl=" + clickhouseUrl + ", database=" + database + ", username="
                + username + "]";
    }
}
