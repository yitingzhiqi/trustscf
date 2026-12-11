package io.github.yitingzhiqi.trustscf.riskagent.downstream;

import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * Clients of the services behind the T302 tools. All of them only read; every request carries
 * {@code X-Caller-Id} so the callee's logs show the agent. A missing base URL stops the service at startup.
 */
@Configuration(proxyBeanMethods = false)
class DownstreamConfiguration {

    static final String CALLER_ID_HEADER = "X-Caller-Id";

    @Bean
    LedgerApi ledgerApi(RiskAgentProperties properties) {
        return proxy(LedgerApi.class, "ledger", properties.ledger(), properties.scfCore().callerId());
    }

    @Bean
    ReconcileApi reconcileApi(RiskAgentProperties properties) {
        return proxy(ReconcileApi.class, "reconcile", properties.reconcile(), properties.scfCore().callerId());
    }

    @Bean
    KnowledgeApi knowledgeApi(RiskAgentProperties properties) {
        return proxy(KnowledgeApi.class, "knowledge", properties.knowledge(), properties.scfCore().callerId());
    }

    @Bean
    IotWindowStore iotWindowStore(RiskAgentProperties properties) {
        RiskAgentProperties.ClickHouse ch = properties.clickhouse();
        RestClient.Builder builder = builder("clickhouse", ch.baseUrl(), ch.connectTimeout(), ch.readTimeout())
                .defaultHeader(CALLER_ID_HEADER, properties.scfCore().callerId())
                .defaultHeader("X-ClickHouse-User", ch.username());
        if (ch.password() != null && !ch.password().isEmpty()) {
            builder.defaultHeader("X-ClickHouse-Key", ch.password());
        }
        return new IotWindowStore(builder.build(), ch.database());
    }

    private static <T> T proxy(Class<T> api, String name, RiskAgentProperties.Service service, String callerId) {
        RestClient client = builder(name, service.baseUrl(), service.connectTimeout(), service.readTimeout())
                .defaultHeader(CALLER_ID_HEADER, callerId)
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client)).build().createClient(api);
    }

    private static RestClient.Builder builder(String name, String baseUrl, Duration connect, Duration read) {
        if (baseUrl == null || baseUrl.isBlank()) {
            String key = name.replace("-", "_").toUpperCase(java.util.Locale.ROOT);
            throw new IllegalStateException("trustscf.risk-agent." + name + ".base-url (TRUSTSCF_RISK_AGENT_" + key
                    + "_BASE_URL) is required");
        }
        var requestFactory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(connect).build());
        requestFactory.setReadTimeout(read);
        return RestClient.builder().baseUrl(baseUrl).requestFactory(requestFactory);
    }
}
