package io.github.yitingzhiqi.trustscf.riskagent.audit;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentErrorCode;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.LedgerApi;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

@Service
public class RunVerification {

    private final LedgerApi ledger;

    RunVerification(LedgerApi ledger) {
        this.ledger = ledger;
    }

    public View verify(AuditRun run) {
        if (run.status() != AuditRun.Status.COMPLETED) {
            throw new BusinessException(RiskAgentErrorCode.RUN_NOT_COMPLETED);
        }
        String recomputed = RunSummary.recompute(run).sha256();
        String status;
        try {
            status = ledgerStatus(ledger, run.runId(), recomputed);
        } catch (RestClientException e) {
            throw new BusinessException(RiskAgentErrorCode.LEDGER_UNAVAILABLE);
        }
        boolean intact = recomputed.equals(run.summarySha256()) && "MATCH".equals(status);
        return new View(run.runId(), run.summarySha256(), recomputed, status, intact);
    }

    /** @throws RestClientException when the ledger cannot be reached or answers with something else */
    static String ledgerStatus(LedgerApi ledger, String runId, String digest) {
        LedgerApi.VerifyView response = ledger.verify(businessKey(runId), digest);
        String status = response == null ? null : response.status();
        if (!"MATCH".equals(status) && !"MISMATCH".equals(status) && !"NOT_ANCHORED".equals(status)) {
            throw new RestClientException("Unexpected ledger verification status");
        }
        return status;
    }

    static String businessKey(String runId) {
        return "agent-run:" + runId;
    }

    @Schema(name = "RunVerification")
    public record View(String runId, String storedSha256, String recomputedSha256, String ledgerStatus,
            boolean intact) {
    }
}
