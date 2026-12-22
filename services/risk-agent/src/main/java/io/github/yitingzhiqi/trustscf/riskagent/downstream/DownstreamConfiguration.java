package io.github.yitingzhiqi.trustscf.riskagent.downstream;

import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.micrometer.observation.ObservationRegistry;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * Clients for the T302 tools and the T304 audit dispatcher. Every request carries
 * {@code X-Caller-Id} so the callee's logs show the agent. A missing base URL stops the service at startup.
 */
@Configuration(proxyBeanMethods = false)
class DownstreamConfiguration {

    static final String CALLER_ID_HEADER = "X-Caller-Id";

    @Bean
    LedgerApi ledgerApi(RiskAgentProperties properties, ObservationRegistry observations) {
        return proxy(LedgerApi.class, "ledger", properties.ledger(), properties.scfCore().callerId(),
                observations);
    }

    @Bean
    ReconcileApi reconcileApi(RiskAgentProperties properties, ObservationRegistry observations) {
        return proxy(ReconcileApi.class, "reconcile", properties.reconcile(), properties.scfCore().callerId(),
                observations);
    }

    @Bean
    KnowledgeApi knowledgeApi(RiskAgentProperties properties, ObservationRegistry observations) {
        return proxy(KnowledgeApi.class, "knowledge", properties.knowledge(), properties.scfCore().callerId(),
                observations);
    }

    @Bean
    IotQueryApi iotQueryApi(RiskAgentProperties properties, ObservationRegistry observations) {
        return proxy(IotQueryApi.class, "iot-ingest", properties.iotIngest(), properties.scfCore().callerId(),
                observations);
    }

    private static <T> T proxy(Class<T> api, String name, RiskAgentProperties.Service service, String callerId,
            ObservationRegistry observations) {
        RestClient client = builder(name, service.baseUrl(), service.connectTimeout(), service.readTimeout())
                .defaultHeader(CALLER_ID_HEADER, callerId)
                // A span per call, and the trace context for the callee (ADR-0038).
                .observationRegistry(observations)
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
