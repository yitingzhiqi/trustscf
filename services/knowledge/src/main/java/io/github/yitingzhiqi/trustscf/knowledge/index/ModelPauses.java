package io.github.yitingzhiqi.trustscf.knowledge.index;

import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingModelId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Embedding models that just failed and are left alone for a moment (ADR-0047). Without it, every search and every
 * document would first wait for the broken vendor before using the backup. Shared by the indexer and the searches of
 * one instance. Only consulted where another model can do the work: a model without an alternative is always asked.
 */
public class ModelPauses {

    private final Duration pause;
    private final Clock clock;
    private final Map<EmbeddingModelId, Instant> until = new ConcurrentHashMap<>();

    public ModelPauses(Duration pause, Clock clock) {
        this.pause = pause;
        this.clock = clock;
    }

    public void failed(EmbeddingModelId model) {
        until.put(model, clock.instant().plus(pause));
    }

    public void succeeded(EmbeddingModelId model) {
        until.remove(model);
    }

    public boolean paused(EmbeddingModelId model) {
        return clock.instant().isBefore(until(model));
    }

    /** When the model may be asked again; in the past when it is not paused. */
    public Instant until(EmbeddingModelId model) {
        return until.getOrDefault(model, Instant.MIN);
    }
}
