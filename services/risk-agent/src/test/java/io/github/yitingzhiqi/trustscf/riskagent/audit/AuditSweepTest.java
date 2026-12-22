package io.github.yitingzhiqi.trustscf.riskagent.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.ai.ModelProvider;
import io.github.yitingzhiqi.trustscf.common.ai.TokenUsage;
import io.github.yitingzhiqi.trustscf.common.ai.ToolChatResult;
import io.github.yitingzhiqi.trustscf.common.ai.ToolStep;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReport.Finding;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReport.Problem;
import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReport.Status;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.LedgerApi;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.client.ResourceAccessException;

/** Every way a stored run can disagree with the chain, and what an unreachable ledger does to the result. */
class AuditSweepTest {

    private static final Instant NOW = Instant.parse("2026-12-22T08:00:00Z");
    private static final Instant LONG_AGO = NOW.minus(Duration.ofDays(1));

    private final TreeMap<String, AuditRun> stored = new TreeMap<>();
    private final Map<String, String> chain = new HashMap<>();
    private final RunAuditStore runs = mock(RunAuditStore.class);
    private final LedgerApi ledger = mock(LedgerApi.class);
    private final AuditReportStore reports = mock(AuditReportStore.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private Instant now = NOW;
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };
    private final AuditSweep sweep = new AuditSweep(runs, ledger, reports, new AuditSweepMetrics(meters, clock),
            new AuditSweepProperties(Duration.ZERO, Duration.ofHours(1), Duration.ofMinutes(15)), clock);

    @BeforeEach
    void wire() {
        when(runs.runIdsAfter(anyString(), eq(AuditSweep.PAGE_SIZE))).thenAnswer(call -> stored
                .tailMap(call.getArgument(0), false).keySet().stream().limit(AuditSweep.PAGE_SIZE).toList());
        when(runs.find(anyString())).thenAnswer(call -> Optional.ofNullable(stored.get(call.<String>getArgument(0))));
        when(ledger.verify(anyString(), anyString())).thenAnswer(call -> {
            String hash = chain.get(call.<String>getArgument(0));
            return new LedgerApi.VerifyView(hash == null ? "NOT_ANCHORED"
                    : hash.equals(call.getArgument(1)) ? "MATCH" : "MISMATCH", hash);
        });
        when(reports.save(any())).thenReturn(7L);
    }

    private static AuditRun completed(String id, Instant finished) {
        var step = new ToolStep(1, "call-1", "getReceivable", "{\"receivableId\":\"42\"}", "{\"status\":\"CONFIRMED\"}",
                false, Duration.ofMillis(5));
        return AuditRun.running(id, AuditRun.Kind.QUESTION, "FUNDER:bank-1", "question", 1, finished.minusSeconds(9))
                .completed(new ToolChatResult("answer", ToolChatResult.Outcome.ANSWERED, ModelProvider.QWEN, "qwen-plus",
                        "stop", 1, List.of(step), TokenUsage.NONE, Duration.ZERO), finished);
    }

    private static AuditRun withStatus(AuditRun run, AuditRun.Status status, String summary) {
        return new AuditRun(run.runId(), run.kind(), run.requestedBy(), run.question(), run.questionSha256(), status,
                run.attempts(), run.startedAt(), run.finishedAt(), run.result(), run.steps(), summary,
                run.anchorStatus());
    }

    private static AuditRun withQuestion(AuditRun run, String question) {
        return new AuditRun(run.runId(), run.kind(), run.requestedBy(), question, run.questionSha256(), run.status(),
                run.attempts(), run.startedAt(), run.finishedAt(), run.result(), run.steps(), run.summarySha256(),
                run.anchorStatus());
    }

    private static AuditRun withArguments(AuditRun run, String arguments, boolean truncated) {
        AuditRun.Step s = run.steps().getFirst();
        var step = new AuditRun.Step(s.seq(), s.turn(), s.callId(), s.tool(), arguments, truncated,
                s.argumentsSha256(), s.failed(), s.resultSha256(), s.resultChars(), s.latencyMs(),
                s.injectionSignals());
        return new AuditRun(run.runId(), run.kind(), run.requestedBy(), run.question(), run.questionSha256(),
                run.status(), run.attempts(), run.startedAt(), run.finishedAt(), run.result(), List.of(step),
                run.summarySha256(), run.anchorStatus());
    }

    private AuditRun anchored(String id) {
        AuditRun run = completed(id, LONG_AGO);
        stored.put(id, run);
        chain.put("agent-run:" + id, run.summarySha256());
        return run;
    }

    private double problems(Problem problem) {
        return meters.get("trustscf.agent.audit.problem.runs").tag("problem", problem.name()).gauge().value();
    }

    private double age() {
        return meters.get("trustscf.agent.audit.age.seconds").gauge().value();
    }

    private void assertTampered(String id) {
        AuditReport report = sweep.sweep().orElseThrow();
        assertThat(report.findings()).extracting(Finding::runId, Finding::problem)
                .containsExactly(tuple(id, Problem.TAMPERED));
        assertThat(problems(Problem.TAMPERED)).isEqualTo(1);
    }

    @Test
    void countsHealthyRunsOfEveryKindAcrossPages() {
        for (int i = 0; i < AuditSweep.PAGE_SIZE + 1; i++) {
            anchored("run-%04d".formatted(i));
        }
        stored.put("failed", withStatus(AuditRun.running("failed", AuditRun.Kind.QUESTION, "FUNDER:bank-1", "q", 1,
                LONG_AGO), AuditRun.Status.FAILED, null));
        stored.put("recent", completed("recent", NOW.minus(Duration.ofMinutes(14))));

        AuditReport report = sweep.sweep().orElseThrow();
        assertThat(report.id()).isEqualTo(7);
        assertThat(report.status()).isEqualTo(Status.COMPLETE);
        assertThat(report.runs()).isEqualTo(new AuditReport.Tally(AuditSweep.PAGE_SIZE + 3, AuditSweep.PAGE_SIZE + 1,
                1, 1, 0));
        assertThat(report.problemCount()).isZero();
        assertThat(report.findings()).isEmpty();
    }

    @Test
    void findsAnEditedTextEvenWhenTheStoredDigestWasRecomputedToo() {
        AuditRun original = anchored("a");
        AuditRun edited = withQuestion(original, "another question");
        stored.put("a", edited);
        assertTampered("a");

        // The intruder also updates summary_sha256, so the row is consistent in itself. Only the chain disagrees.
        String consistent = RunSummary.recompute(edited).sha256();
        stored.put("a", withStatus(edited, AuditRun.Status.COMPLETED, consistent));
        AuditReport report = sweep.sweep().orElseThrow();
        assertThat(report.findings()).containsExactly(
                new Finding("a", Problem.TAMPERED, consistent, consistent, "MISMATCH"));
    }

    @Test
    void findsAnEditedStoredDigest() {
        stored.put("a", withStatus(anchored("a"), AuditRun.Status.COMPLETED, "f".repeat(64)));
        assertTampered("a");
    }

    @Test
    void findsEditedToolArgumentsUnlessOnlyTheirDigestIsLeft() {
        AuditRun original = anchored("a");
        stored.put("a", withArguments(original, "{\"receivableId\":\"43\"}", false));
        assertTampered("a");
        // Claiming that the text was cut does not help: a cut text has exactly the maximum length.
        stored.put("a", withArguments(original, "{\"receivableId\":\"43\"}", true));
        assertTampered("a");
    }

    @Test
    void findsACompletedRunThatWasMarkedAsFailed() {
        AuditRun original = anchored("a");
        stored.put("a", withStatus(original, AuditRun.Status.FAILED, null));
        assertTampered("a");
        chain.clear();
        stored.put("a", withStatus(original, AuditRun.Status.FAILED, original.summarySha256()));
        assertTampered("a");
    }

    @Test
    void reportsRunsThatAreMissingUnreadableOrNeverAnchored() {
        anchored("a");
        when(runs.find("a")).thenThrow(new IllegalArgumentException("No enum constant"));
        stored.put("b", completed("b", NOW.minus(Duration.ofMinutes(15))));
        when(runs.missingProposalRuns()).thenReturn(List.of("c"));

        AuditReport report = sweep.sweep().orElseThrow();
        assertThat(report.status()).isEqualTo(Status.COMPLETE);
        assertThat(report.problems()).isEqualTo(Map.of(Problem.TAMPERED, 0, Problem.UNREADABLE, 1,
                Problem.MISSING, 1, Problem.UNANCHORED, 1));
        assertThat(report.findings()).extracting(Finding::runId).containsExactly("a", "b", "c");
    }

    @Test
    void aRunThatCompletesDuringTheCheckIsNotAProblem() {
        AuditRun done = anchored("a");
        AuditRun before = AuditRun.running("a", AuditRun.Kind.QUESTION, "FUNDER:bank-1", "question", 1, LONG_AGO);
        when(runs.find("a")).thenReturn(Optional.of(before)).thenReturn(Optional.of(done));
        AuditReport report = sweep.sweep().orElseThrow();
        assertThat(report.problemCount()).isZero();
        assertThat(report.runs().intact()).isEqualTo(1);
    }

    @Test
    void anUnreachableLedgerEndsTheSweepEarlyAndIsNeverReportedAsTampering() {
        for (int i = 0; i < 20; i++) {
            anchored("run-%02d".formatted(i));
        }
        when(ledger.verify(anyString(), anyString())).thenThrow(new ResourceAccessException("refused"));
        now = NOW.plusSeconds(60);
        AuditReport report = sweep.sweep().orElseThrow();
        assertThat(report.status()).isEqualTo(Status.INCOMPLETE);
        assertThat(report.runs().unchecked()).isEqualTo(AuditSweep.MAX_LEDGER_FAILURES_IN_A_ROW);
        assertThat(report.problemCount()).isZero();
        verify(ledger, times(AuditSweep.MAX_LEDGER_FAILURES_IN_A_ROW)).verify(anyString(), anyString());
        assertThat(age()).isEqualTo(60);
    }

    @Test
    void localMismatchesDoNotHideThatTheLedgerIsDown() {
        for (int i = 0; i < 20; i++) {
            String id = "run-%02d".formatted(i);
            // Alternates between the two branches that can tell without the ledger.
            stored.put(id, withStatus(anchored(id), i % 2 == 0 ? AuditRun.Status.COMPLETED : AuditRun.Status.FAILED,
                    "f".repeat(64)));
        }
        when(ledger.verify(anyString(), anyString())).thenThrow(new ResourceAccessException("refused"));
        now = NOW.plusSeconds(60);
        AuditReport report = sweep.sweep().orElseThrow();
        assertThat(report.status()).isEqualTo(Status.INCOMPLETE);
        assertThat(report.runs().total()).isEqualTo(AuditSweep.MAX_LEDGER_FAILURES_IN_A_ROW);
        assertThat(report.runs().unchecked()).isEqualTo(AuditSweep.MAX_LEDGER_FAILURES_IN_A_ROW);
        assertThat(problems(Problem.TAMPERED)).isEqualTo(AuditSweep.MAX_LEDGER_FAILURES_IN_A_ROW);
        assertThat(age()).isEqualTo(60);
    }

    @Test
    void anUnexpectedLedgerAnswerCountsAsUnchecked() {
        anchored("a");
        when(ledger.verify(anyString(), anyString())).thenReturn(new LedgerApi.VerifyView("MAYBE", null));
        assertThat(sweep.sweep().orElseThrow().status()).isEqualTo(Status.INCOMPLETE);
    }

    @Test
    void aPartialSweepDoesNotClearAnEarlierProblemButACompleteOneDoes() {
        AuditRun original = anchored("a");
        stored.put("a", withStatus(original, AuditRun.Status.COMPLETED, "f".repeat(64)));
        sweep.sweep();
        assertThat(problems(Problem.TAMPERED)).isEqualTo(1);

        stored.put("a", original);
        when(ledger.verify(anyString(), anyString())).thenReturn(null);
        now = NOW.plusSeconds(100);
        sweep.sweep();
        assertThat(problems(Problem.TAMPERED)).isEqualTo(1);
        assertThat(age()).isEqualTo(100);

        when(ledger.verify(anyString(), anyString())).thenReturn(new LedgerApi.VerifyView("MATCH", null));
        sweep.sweep();
        assertThat(problems(Problem.TAMPERED)).isZero();
        assertThat(age()).isZero();
    }

    @Test
    void theAlertDoesNotDependOnStoringTheReport() {
        stored.put("a", withStatus(anchored("a"), AuditRun.Status.COMPLETED, "f".repeat(64)));
        when(reports.save(any())).thenThrow(new DataAccessResourceFailureException("read only"));
        assertThatThrownBy(sweep::sweep).isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(problems(Problem.TAMPERED)).isEqualTo(1);
    }

    @Test
    void aDatabaseFailureIsNotReportedAsAnUnreadableRun() {
        anchored("a");
        when(runs.find("a")).thenThrow(new DataAccessResourceFailureException("gone"));
        now = NOW.plusSeconds(30);
        assertThatThrownBy(sweep::sweep).isInstanceOf(DataAccessResourceFailureException.class);
        verify(reports, never()).save(any());
        assertThat(age()).isEqualTo(30);
    }

    @Test
    void keepsACappedNumberOfFindingsPerProblemButCountsAll() {
        for (int i = 0; i < AuditSweep.MAX_FINDINGS_PER_PROBLEM + 5; i++) {
            String id = "a-%04d".formatted(i);
            stored.put(id, completed(id, LONG_AGO));
        }
        stored.put("z", withStatus(anchored("z"), AuditRun.Status.COMPLETED, "f".repeat(64)));
        AuditReport report = sweep.sweep().orElseThrow();
        assertThat(report.problems()).containsEntry(Problem.UNANCHORED, AuditSweep.MAX_FINDINGS_PER_PROBLEM + 5)
                .containsEntry(Problem.TAMPERED, 1);
        assertThat(report.findings()).hasSize(AuditSweep.MAX_FINDINGS_PER_PROBLEM + 1)
                .last().extracting(Finding::runId).isEqualTo("z");
    }

    @Test
    void anInterruptedSweepLeavesNoReport() {
        anchored("a");
        Thread.currentThread().interrupt();
        try {
            assertThat(sweep.sweep()).isEmpty();
        } finally {
            assertThat(Thread.interrupted()).isTrue();
        }
        verify(reports, never()).save(any());
    }
}
