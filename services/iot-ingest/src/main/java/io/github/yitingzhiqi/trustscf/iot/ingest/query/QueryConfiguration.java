package io.github.yitingzhiqi.trustscf.iot.ingest.query;

import java.net.http.HttpClient;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
class QueryConfiguration {

    @Bean
    BatchWindowRepository batchWindowRepository(IotQueryProperties properties) {
        String url = properties.clickhouseUrl();
        if (url == null || url.isBlank()) {
            // Ingestion does not need ClickHouse; only this query does, and it says so per request.
            return new BatchWindowRepository(null, properties.database()) {
                @Override
                public List<Row> windows(String batchId, int limit) {
                    throw new IllegalStateException("trustscf.iot.query.clickhouse-url"
                            + " (TRUSTSCF_IOT_QUERY_CLICKHOUSE_URL) is not set");
                }
            };
        }
        var requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(properties.connectTimeout()).build());
        requestFactory.setReadTimeout(properties.readTimeout());
        RestClient.Builder builder = RestClient.builder().baseUrl(url).requestFactory(requestFactory)
                .defaultHeader("X-ClickHouse-User", properties.username());
        if (properties.password() != null && !properties.password().isEmpty()) {
            builder.defaultHeader("X-ClickHouse-Key", properties.password());
        }
        return new BatchWindowRepository(builder.build(), properties.database());
    }
}
