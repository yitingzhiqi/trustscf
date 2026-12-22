package io.github.yitingzhiqi.trustscf.riskagent.audit;

import io.github.yitingzhiqi.trustscf.riskagent.audit.AuditReport.Problem;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/** Kept in memory, not read back from the report table, which an intruder could edit along with the runs. */
@Component
class AuditSweepMetrics {

    private final Map<Problem, AtomicInteger> problems = new EnumMap<>(Problem.class);
    /** Until the first complete sweep the age counts from startup, so a sweep that never works is noticed too. */
    private volatile Instant lastComplete;

    AuditSweepMetrics(MeterRegistry meters, Clock clock) {
        lastComplete = clock.instant();
        for (Problem problem : Problem.values()) {
            var count = new AtomicInteger();
            problems.put(problem, count);
            Gauge.builder("trustscf.agent.audit.problem.runs", count, AtomicInteger::get)
                    .tag("problem", problem.name()).register(meters);
        }
        Gauge.builder("trustscf.agent.audit.age.seconds", this,
                m -> Math.max(0, Duration.between(m.lastComplete, clock.instant()).toSeconds())).register(meters);
    }

    void record(AuditReport report) {
        boolean complete = report.status() == AuditReport.Status.COMPLETE;
        // A partial sweep can add problems but cannot show that an earlier one is gone.
        report.problems().forEach((problem, count) -> problems.get(problem)
                .updateAndGet(previous -> complete ? count : Math.max(previous, count)));
        if (complete) {
            lastComplete = report.finishedAt();
        }
    }
}
