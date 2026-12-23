package io.github.yitingzhiqi.trustscf.riskagent.audit;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReport.Finding;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReport.Problem;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Who may read the reports, and what they look like. */
class AuditReportControllerTest {

    private static final String BASE = "/api/risk-agent/ops/audit-reports";

    private final AuditReportStore reports = mock(AuditReportStore.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AuditReportController(reports))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    private static AuditReport report() {
        return new AuditReport(7L, AuditReport.Status.COMPLETE, Instant.EPOCH, Instant.EPOCH.plusSeconds(2),
                new AuditReport.Tally(3, 2, 0, 0, 0), Map.of(Problem.TAMPERED, 1),
                List.of(new Finding("run-1", Problem.TAMPERED, "a", "b", "MISMATCH")));
    }

    private static MockHttpServletRequestBuilder asOperator(MockHttpServletRequestBuilder request) {
        return request.header("X-Caller-Id", "ops-1").header("X-Caller-Roles", "OPERATOR");
    }

    @Test
    void everyoneButAnOperatorIsRefused() throws Exception {
        for (String path : new String[] {BASE, BASE + "/7"}) {
            for (String roles : new String[] {"", "FUNDER,BUYER,SUPPLIER,RISK_AGENT", "operator", "OPERATORS"}) {
                mvc.perform(get(path).header("X-Caller-Id", "someone").header("X-Caller-Roles", roles))
                        .andExpect(status().isForbidden());
            }
            mvc.perform(get(path).header("X-Caller-Roles", "OPERATOR")).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(reports);
    }

    @Test
    void listsNewestFirstAndPagesByTheLastId() throws Exception {
        when(reports.list(Long.MAX_VALUE, 20)).thenReturn(List.of(report()));
        when(reports.list(7, 5)).thenReturn(List.of());
        mvc.perform(asOperator(get(BASE))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value("7"))
                .andExpect(jsonPath("$[0].runs.total").value(3))
                .andExpect(jsonPath("$[0].problems.TAMPERED").value(1))
                .andExpect(jsonPath("$[0].problems.MISSING").value(0))
                .andExpect(jsonPath("$[0].findings").doesNotExist());
        mvc.perform(asOperator(get(BASE + "?beforeId=7&limit=5"))).andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        mvc.perform(asOperator(get(BASE + "?limit=201"))).andExpect(status().isBadRequest());
    }

    @Test
    void showsTheFindingsOfOneReport() throws Exception {
        when(reports.find(7)).thenReturn(Optional.of(report()));
        when(reports.find(8)).thenReturn(Optional.empty());
        mvc.perform(asOperator(get(BASE + "/7"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.report.status").value("COMPLETE"))
                .andExpect(jsonPath("$.findings[0].runId").value("run-1"))
                .andExpect(jsonPath("$.findings[0].problem").value("TAMPERED"))
                .andExpect(jsonPath("$.findings[0].ledgerStatus").value("MISMATCH"));
        mvc.perform(asOperator(get(BASE + "/8"))).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RISK_AGENT.AUDIT_REPORT_NOT_FOUND"));
    }
}
