package io.github.yitingzhiqi.trustscf.knowledge.index;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingModelId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class ModelPausesTest {

    private static final EmbeddingModelId QWEN = EmbeddingModelId.parse("qwen/text-embedding-v4");
    private static final EmbeddingModelId OPENAI = EmbeddingModelId.parse("openai/text-embedding-3-large");

    private Instant now = Instant.parse("2026-12-23T08:00:00Z");
    private final ModelPauses pauses = new ModelPauses(Duration.ofSeconds(30), new Clock() {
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
    });

    @Test
    void aFailurePausesOnlyThatModelAndOnlyForAWhile() {
        assertThat(pauses.paused(QWEN)).isFalse();

        pauses.failed(QWEN);
        assertThat(pauses.paused(QWEN)).isTrue();
        assertThat(pauses.paused(OPENAI)).isFalse();

        now = now.plusSeconds(30);
        assertThat(pauses.paused(QWEN)).isFalse();
    }

    @Test
    void aSuccessEndsThePause() {
        pauses.failed(QWEN);
        pauses.succeeded(QWEN);
        assertThat(pauses.paused(QWEN)).isFalse();
    }
}
