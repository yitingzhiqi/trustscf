package io.github.yitingzhiqi.trustscf.riskagent.audit;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentErrorCode;
import io.github.yitingzhiqi.trustscf.riskagent.review.Caller;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** What the sweeps found (T618, ADR-0042). Digests and run ids only, never a question or an answer. */
@Tag(name = "Audit reports", description = "OPERATOR only: scheduled checks of the stored runs against the chain")
@RestController
@RequestMapping("/api/risk-agent/ops/audit-reports")
class AuditReportController {

    record ReportView(String id, AuditReport.Status status, Instant startedAt, Instant finishedAt,
            AuditReport.Tally runs, Map<AuditReport.Problem, Integer> problems) {

        static ReportView of(AuditReport report) {
            return new ReportView(Long.toString(report.id()), report.status(), report.startedAt(),
                    report.finishedAt(), report.runs(), report.problems());
        }
    }

    record ReportDetailView(ReportView report, List<AuditReport.Finding> findings) {
    }

    private final AuditReportStore reports;

    AuditReportController(AuditReportStore reports) {
        this.reports = reports;
    }

    @Operation(summary = "List audit reports",
            description = "OPERATOR only. Newest first; pass the last id of a page as `beforeId` to get the next one.")
    @ApiResponse(responseCode = "200", description = "One page")
    @ApiResponse(responseCode = "400", description = "Limit out of range")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @GetMapping
    List<ReportView> list(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles,
            @RequestParam(required = false) @Min(1) Long beforeId,
            @RequestParam(defaultValue = "20") @Min(1) @Max(200) int limit) {
        Caller.of(callerId, roles).requireOperator();
        return reports.list(beforeId == null ? Long.MAX_VALUE : beforeId, limit).stream().map(ReportView::of).toList();
    }

    @Operation(summary = "Get an audit report with its findings",
            description = "OPERATOR only. At most 100 findings per problem are kept; the counts are complete.")
    @ApiResponse(responseCode = "200", description = "The report")
    @ApiResponse(responseCode = "403", description = "The caller is not an operator")
    @ApiResponse(responseCode = "404", description = "No such report")
    @GetMapping("/{id}")
    ReportDetailView get(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles, @PathVariable long id) {
        Caller.of(callerId, roles).requireOperator();
        AuditReport report = reports.find(id)
                .orElseThrow(() -> new BusinessException(RiskAgentErrorCode.AUDIT_REPORT_NOT_FOUND));
        return new ReportDetailView(ReportView.of(report), report.findings());
    }
}
