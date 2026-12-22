package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Periodically indexes the PENDING versions of every generation, the active one first; see {@link IndexDispatcher}.
 * Batches alternate, so a rebuild delays a new import by at most one batch.
 */
public class IndexScheduler {

    private static final Logger log = LoggerFactory.getLogger(IndexScheduler.class);

    private final IndexDispatcher dispatcher;
    private final IndexGenerations generations;
    private final Function<IndexGeneration, IndexTarget> targets;
    private final int batchSize;

    public IndexScheduler(IndexDispatcher dispatcher, IndexGenerations generations,
            Function<IndexGeneration, IndexTarget> targets, int batchSize) {
        this.generations = generations;
        this.targets = targets;
        this.dispatcher = dispatcher;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${trustscf.knowledge.index.dispatch.poll-interval:2s}",
            initialDelayString = "${trustscf.knowledge.index.dispatch.poll-interval:2s}")
    public void run() {
        try {
            generations.finishDrops();
            boolean more;
            do {
                more = false;
                // Read again every round: a switch or a drop applies to the next batch.
                for (IndexGeneration generation : generations.writable()) {
                    more |= dispatcher.indexDue(targets.apply(generation), batchSize) == batchSize;
                }
            } while (more);
        } catch (RuntimeException e) {
            // Database hiccup: log and try again next tick; the scheduler thread must survive.
            log.error("Index run failed", e);
        }
    }
}
