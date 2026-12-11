package io.github.yitingzhiqi.trustscf.riskagent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.NoDatabase;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentLiveIT;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The real model on a financing review (T303): does it answer in the review format, and does its evidence
 * survive {@link AdviceParser}'s check? Opt-in like {@code RiskAgentLiveIT}:
 * {@code -Dit.test=FinancingReviewLiveIT -Dtrustscf.ai.live=true} with {@code TRUSTSCF_DASHSCOPE_API_KEY} set.
 */
@SpringBootTest(properties = NoDatabase.EXCLUDE)
class FinancingReviewLiveIT extends NoDatabase {

    static final FakeHttp SCF = new FakeHttp();

    @TestBean
    ProposalStore store;

    static ProposalStore store() {
        return new InMemoryProposalStore();
    }

    @BeforeAll
    static void live() {
        assumeTrue(Boolean.getBoolean("trustscf.ai.live"), "live model calls are off (-Dtrustscf.ai.live=true)");
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("trustscf.risk-agent.scf-core.base-url", () -> SCF.url(""));
        for (String service : new String[] {"reconcile", "ledger", "knowledge", "iot-ingest"}) {
            registry.add("trustscf.risk-agent." + service + ".base-url", () -> SCF.url(""));
        }
    }

    @AfterAll
    static void stop() {
        SCF.close();
    }

    @Autowired
    FinancingReviewService reviews;

    @Test
    void modelAnswersInTheReviewFormatWithEvidenceItRead() {
        SCF.always(RiskAgentLiveIT::financingReviewWorld);

        Proposal p = reviews.review(new Caller("FUNDER:bank-1", Set.of("FUNDER")), "live-1", 42, 77).proposal();

        JsonNode advice = JsonMapper.builder().build().readTree(p.adviceJson());
        System.out.printf("live review: recommendation=%s advice=%s%n", p.recommendation(), advice);
        assertThat(advice.path("downgrade").isNull()).as("advice was readable and its evidence verified").isTrue();
        assertThat(advice.path("evidence").size()).isPositive();
        assertThat(p.recommendation()).isNotEqualTo(RiskAdvice.Recommendation.APPROVE);
        assertThat(advice.path("summary").asString()).contains("超温");
    }
}
