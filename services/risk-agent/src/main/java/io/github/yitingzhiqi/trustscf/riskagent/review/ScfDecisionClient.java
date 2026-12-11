package io.github.yitingzhiqi.trustscf.riskagent.review;

import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentProperties;
import io.github.yitingzhiqi.trustscf.riskagent.scf.ScfCoreApi.FinancingView;
import java.net.http.HttpClient;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Carries out a funder's decision on scf-core's own approval and rejection endpoints (T303), as that funder:
 * their {@code X-Caller-Id} and {@code X-Caller-Roles} are forwarded, so scf-core authorises the person, not
 * risk-agent. The agent's identity ({@code RISK_AGENT}, read-only) is never used here.
 *
 * <p>This class is not a {@code RiskTool} and nothing that is may depend on it ({@code ToolIsolationTest}):
 * the model cannot reach it. Only {@link FinancingReviewService#decide} calls it, after a person asked.
 */
@Component
class ScfDecisionClient {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final RestClient client;

    ScfDecisionClient(RiskAgentProperties properties) {
        RiskAgentProperties.ScfCore scf = properties.scfCore();
        var requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(scf.connectTimeout()).build());
        requestFactory.setReadTimeout(scf.readTimeout());
        this.client = RestClient.builder().baseUrl(scf.baseUrl()).requestFactory(requestFactory).build();
    }

    /**
     * {@code POST /api/scf/receivables/{r}/financings/{f}/approval} or {@code /rejection}.
     *
     * @throws org.springframework.web.client.RestClientResponseException when scf-core refuses
     * @throws org.springframework.web.client.RestClientException when it cannot be reached
     */
    FinancingView decide(Caller funder, Proposal proposal, Proposal.Decision decision) {
        String action = decision == Proposal.Decision.APPROVE ? "approval" : "rejection";
        return client.post()
                .uri("/api/scf/receivables/{r}/financings/{f}/" + action, proposal.receivableId(), proposal.financingId())
                .header(Caller.ID_HEADER, funder.id())
                .header(Caller.ROLES_HEADER, funder.rolesHeader())
                .header(IDEMPOTENCY_KEY, proposal.scfRequestId())
                .retrieve()
                .body(FinancingView.class);
    }
}
