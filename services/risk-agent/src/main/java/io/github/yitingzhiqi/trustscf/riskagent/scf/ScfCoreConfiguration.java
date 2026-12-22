package io.github.yitingzhiqi.trustscf.riskagent.scf;

import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.micrometer.observation.ObservationRegistry;
import java.net.http.HttpClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/**
 * Wires the scf-core client. Every request carries {@code X-Caller-Id} and {@code X-Caller-Roles: RISK_AGENT}
 * (T112): scf-core lets that role read any order, receivable or financing and change none of them, so even a
 * tool that tried to write would be refused there as well (ADR-0008, defence in depth).
 */
@Configuration(proxyBeanMethods = false)
class ScfCoreConfiguration {

    static final String CALLER_ID_HEADER = "X-Caller-Id";
    static final String CALLER_ROLES_HEADER = "X-Caller-Roles";
    static final String RISK_AGENT_ROLE = "RISK_AGENT";

    @Bean
    ScfCoreApi scfCoreApi(RiskAgentProperties properties, ObservationRegistry observations) {
        RiskAgentProperties.ScfCore scf = properties.scfCore();
        if (scf.baseUrl() == null || scf.baseUrl().isBlank()) {
            throw new IllegalStateException("trustscf.risk-agent.scf-core.base-url (TRUSTSCF_RISK_AGENT_SCF_CORE_BASE_URL)"
                    + " is required, e.g. http://scf-core:8080");
        }
        var requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(scf.connectTimeout()).build());
        requestFactory.setReadTimeout(scf.readTimeout());
        RestClient client = RestClient.builder()
                .baseUrl(scf.baseUrl())
                .requestFactory(requestFactory)
                // A span per call, and the trace context for the callee (ADR-0038).
                .observationRegistry(observations)
                .defaultHeader(CALLER_ID_HEADER, scf.callerId())
                .defaultHeader(CALLER_ROLES_HEADER, RISK_AGENT_ROLE)
                .build();
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client)).build()
                .createClient(ScfCoreApi.class);
    }
}
