package io.github.yitingzhiqi.trustscf.riskagent.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class RunSummaryTest {

    private static RunSummary summary(String answerHash, String resultHash) {
        var step = new AuditRun.Step(1, 1, "call-1", "getOrder", "{}", false, "c".repeat(64), false,
                resultHash, 20, 10, List.of());
        return new RunSummary("01234567-89ab-cdef-0123-456789abcdef", AuditRun.Kind.QUESTION, "FUNDER:bank",
                "a".repeat(64), "QWEN", "千问\"\\\n", "ANSWERED", answerHash, 2, 31, 11,
                Instant.parse("2026-12-11T08:00:00.123456Z"), Instant.parse("2026-12-11T08:00:01Z"), List.of(step));
    }

    @Test
    void fixedVersionOneDigestIncludesEscapingAndMillisecondUtcTimes() {
        assertThat(summary("b".repeat(64), "d".repeat(64)).sha256())
                .isEqualTo("5cf932245814b93fb160e266f4161cf4655a7f2bf882013e6d73337c4f449c9d");
    }

    @Test
    void changingAnswerOrToolResultChangesTheDigest() {
        String original = summary("b".repeat(64), "d".repeat(64)).sha256();
        assertThat(summary("1".repeat(64), "d".repeat(64)).sha256()).isNotEqualTo(original);
        assertThat(summary("b".repeat(64), "1".repeat(64)).sha256()).isNotEqualTo(original);
    }
}
