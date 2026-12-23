package io.github.yitingzhiqi.trustscf.riskagent.audit;

import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReport.Finding;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReport.Problem;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.LedgerApi;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

/**
 * Compares every stored run with the chain (T618, ADR-0042).
 *
 * <p>It assumes that somebody may have edited the database, so no column decides on its own that a run needs no
 * check: a run marked as failed is still looked up on chain, and earlier reports are never consulted.
 */
@Component
class AuditSweep {

    static final int PAGE_SIZE = 200;
    static final int MAX_FINDINGS_PER_PROBLEM = 100;
    /** Each failed call may cost a full timeout; after this many in a row the ledger is considered down. */
    static final int MAX_LEDGER_FAILURES_IN_A_ROW = 5;

    private static final Logger log = LoggerFactory.getLogger(AuditSweep.class);
    /** Asks whether a key is on chain at all: a run that never completed has no digest to compare. */
    private static final String NO_DIGEST = "0".repeat(64);

    private enum Verdict { INTACT, NOT_FINISHED, PENDING, UNCHECKED, PROBLEM }

    /** Whether the ledger answered is separate from the verdict: a row can already contradict itself. */
    private enum LedgerCall { NOT_NEEDED, ANSWERED, FAILED }

    private record Check(Verdict verdict, Finding finding, LedgerCall ledger) {

        static Check of(Verdict verdict, LedgerCall ledger) {
            return new Check(verdict, null, ledger);
        }

        static Check problem(Problem problem, String runId, String stored, String recomputed, String ledgerStatus,
                LedgerCall ledger) {
            return new Check(Verdict.PROBLEM, new Finding(runId, problem, stored, recomputed, ledgerStatus), ledger);
        }
    }

    private final RunAuditStore runs;
    private final LedgerApi ledger;
    private final AuditReportStore reports;
    private final AuditSweepMetrics metrics;
    private final AuditSweepProperties properties;
    private final Clock clock;

    AuditSweep(RunAuditStore runs, LedgerApi ledger, AuditReportStore reports, AuditSweepMetrics metrics,
            AuditSweepProperties properties, Clock clock) {
        this.runs = runs;
        this.ledger = ledger;
        this.reports = reports;
        this.metrics = metrics;
        this.properties = properties;
        this.clock = clock;
    }

    /** @return the report, or empty when the thread was interrupted: a shutdown is not a result */
    Optional<AuditReport> sweep() {
        Instant started = clock.instant();
        var verdicts = new EnumMap<Verdict, Integer>(Verdict.class);
        var problems = new EnumMap<Problem, Integer>(Problem.class);
        var findings = new ArrayList<Finding>();
        int unchecked = 0;
        int failuresInARow = 0;
        String after = "";
        List<String> page;
        pages:
        do {
            page = runs.runIdsAfter(after, PAGE_SIZE);
            for (String runId : page) {
                if (Thread.currentThread().isInterrupted()) {
                    return Optional.empty();
                }
                Check check = check(runId);
                if (check.verdict() == Verdict.PROBLEM) {
                    // The run may have completed or been anchored between the read and the ledger call.
                    check = check(runId);
                }
                verdicts.merge(check.verdict(), 1, Integer::sum);
                if (check.verdict() == Verdict.PROBLEM) {
                    add(check.finding(), problems, findings);
                }
                if (check.ledger() == LedgerCall.FAILED) {
                    unchecked++;
                    failuresInARow++;
                } else if (check.ledger() == LedgerCall.ANSWERED) {
                    failuresInARow = 0;
                }
                if (failuresInARow == MAX_LEDGER_FAILURES_IN_A_ROW) {
                    break pages;
                }
            }
            after = page.isEmpty() ? after : page.getLast();
        } while (page.size() == PAGE_SIZE);
        for (String runId : runs.missingProposalRuns()) {
            add(new Finding(runId, Problem.MISSING, null, null, null), problems, findings);
        }
        if (Thread.currentThread().isInterrupted()) {
            return Optional.empty();
        }

        var tally = new AuditReport.Tally(verdicts.values().stream().mapToInt(Integer::intValue).sum(),
                verdicts.getOrDefault(Verdict.INTACT, 0), verdicts.getOrDefault(Verdict.NOT_FINISHED, 0),
                verdicts.getOrDefault(Verdict.PENDING, 0), unchecked);
        var report = new AuditReport(null,
                unchecked == 0 ? AuditReport.Status.COMPLETE : AuditReport.Status.INCOMPLETE,
                started, clock.instant(), tally, problems, findings);
        // Alert first: storing the report needs the very database that is in doubt.
        metrics.record(report);
        write(report);
        long id = reports.save(report);
        return Optional.of(new AuditReport(id, report.status(), report.startedAt(), report.finishedAt(),
                report.runs(), report.problems(), report.findings()));
    }

    private static void add(Finding finding, Map<Problem, Integer> problems, List<Finding> findings) {
        if (problems.merge(finding.problem(), 1, Integer::sum) <= MAX_FINDINGS_PER_PROBLEM) {
            findings.add(finding);
        }
    }

    private Check check(String runId) {
        AuditRun run;
        String recomputed;
        try {
            Optional<AuditRun> found = runs.find(runId);
            if (found.isEmpty()) {
                // Listed a moment ago, and this service never deletes a run.
                return Check.problem(Problem.MISSING, runId, null, null, null, LedgerCall.NOT_NEEDED);
            }
            run = found.get();
            recomputed = run.status() == AuditRun.Status.COMPLETED ? RunSummary.recompute(run).sha256() : null;
        } catch (DataAccessException e) {
            throw e;
        } catch (RuntimeException e) {
            // An unknown enum value, a missing outcome: not something this service wrote.
            return Check.problem(Problem.UNREADABLE, runId, null, null, null, LedgerCall.NOT_NEEDED);
        }

        String onChain;
        try {
            onChain = RunVerification.ledgerStatus(ledger, runId, recomputed == null ? NO_DIGEST : recomputed);
        } catch (RestClientException e) {
            onChain = null;
        }
        LedgerCall call = onChain == null ? LedgerCall.FAILED : LedgerCall.ANSWERED;
        String stored = run.summarySha256();
        if (recomputed == null) {
            // Never completed, so neither a stored digest nor an anchor can exist.
            if (stored != null || (onChain != null && !"NOT_ANCHORED".equals(onChain))) {
                return Check.problem(Problem.TAMPERED, runId, stored, null, onChain, call);
            }
            return Check.of(onChain == null ? Verdict.UNCHECKED : Verdict.NOT_FINISHED, call);
        }
        if (!recomputed.equals(stored) || "MISMATCH".equals(onChain)) {
            return Check.problem(Problem.TAMPERED, runId, stored, recomputed, onChain, call);
        }
        if (onChain == null) {
            return Check.of(Verdict.UNCHECKED, call);
        }
        if ("MATCH".equals(onChain)) {
            return Check.of(Verdict.INTACT, call);
        }
        return run.finishedAt().plus(properties.anchorGrace()).isAfter(clock.instant())
                ? Check.of(Verdict.PENDING, call)
                : Check.problem(Problem.UNANCHORED, runId, stored, recomputed, onChain, call);
    }

    private static void write(AuditReport report) {
        for (Finding f : report.findings()) {
            log.atError().addKeyValue("event", "agent_audit_finding").addKeyValue("runId", f.runId())
                    .addKeyValue("problem", f.problem()).addKeyValue("storedSha256", f.storedSha256())
                    .addKeyValue("recomputedSha256", f.recomputedSha256())
                    .addKeyValue("ledgerStatus", f.ledgerStatus()).log("Agent audit record failed the sweep");
        }
        (report.problemCount() > 0 ? log.atError()
                : report.status() == AuditReport.Status.INCOMPLETE ? log.atWarn() : log.atInfo())
                .addKeyValue("event", "agent_audit_sweep").addKeyValue("status", report.status())
                .addKeyValue("runs", report.runs()).addKeyValue("problems", report.problems())
                .log("Agent audit sweep finished");
    }
}
