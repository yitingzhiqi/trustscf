package io.github.yitingzhiqi.trustscf.knowledge.index;

import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Rebuilds the index next to the running one, switches searches over, and back (T617, ADR-0041).
 *
 * <p>The row marked ACTIVE in the database is the alias: every search reads it once and then uses the Milvus
 * collection and the Elasticsearch index of that generation, so both stores switch in one transaction. The indexer
 * keeps the standby generation as complete as the active one, before and after the switch, so a rollback is the
 * same operation in the other direction and never brings back outdated documents.
 */
public class IndexGenerations {

    private static final Logger log = LoggerFactory.getLogger(IndexGenerations.class);

    /** Creator of the first generation, which nobody asked for. */
    static final String SYSTEM = "system";

    /** @param outcome what the call did */
    public record Rebuild(Outcome outcome, IndexGeneration generation) {

        public enum Outcome {
            /** A new generation was created; the indexer fills it in the background. */
            STARTED,
            /** The standby already has the configured rules and settings; its FAILED versions are tried again. */
            RESUMED,
            /** The active generation already has them; nothing to do. */
            UP_TO_DATE
        }
    }

    /**
     * How far a generation is.
     *
     * @param counts versions per index status; versions the indexer has not seen yet count as PENDING
     * @param missingVectors INDEXED versions that one collection still lacks, per collection (ADR-0047)
     * @param behind documents the active generation serves better: in a newer version, or with the vectors of a
     *               collection that this one still lacks
     */
    public record Progress(IndexGeneration generation, boolean matchesConfiguration, Map<IndexStatus, Integer> counts,
            Map<VectorSide, Integer> missingVectors, List<String> behind) {
    }

    private final IndexGenerationRepository generations;
    private final IndexRepository index;
    private final IndexStores stores;
    private final IndexProperties properties;
    private final IndexSpec configured;
    private final Clock clock;
    private final TransactionOperations tx;
    private final AtomicBoolean checked = new AtomicBoolean();

    public IndexGenerations(IndexGenerationRepository generations, IndexRepository index, IndexStores stores,
            IndexProperties properties, Clock clock, TransactionOperations tx) {
        this.generations = generations;
        this.index = index;
        this.stores = stores;
        this.properties = properties;
        this.configured = IndexSpec.configured(properties);
        this.clock = clock;
        this.tx = tx;
    }

    public IndexSpec configured() {
        return configured;
    }

    /** The generation that answers searches. Read from the database every time: a switch applies at once. */
    public IndexGeneration active() {
        IndexGeneration active = generations.findActive().orElseGet(this::createFirst);
        if (!checked.getAndSet(true) && !active.spec().equals(configured)) {
            log.warn("Index generation {} was built with {} but the service is configured for {}; searches keep using "
                    + "it until it is rebuilt (make index-rebuild)", active.id(), active.spec(), configured);
        }
        return active;
    }

    /**
     * Generation 1 keeps the names used before generations existed. If V3 found chunks indexed back then, the rules
     * they were made with are unknown, so it counts as outdated.
     */
    private IndexGeneration createFirst() {
        Instant now = clock.instant();
        IndexSpec spec = index.hasIndexed(1) ? configured.withRulesVersion(IndexRules.UNKNOWN) : configured;
        generations.insertFirst(new IndexGeneration(1, GenerationStatus.ACTIVE, spec,
                properties.vectorCollectionName(), properties.keywordIndexName(), SYSTEM, now, SYSTEM, now, null,
                null, null));
        return generations.findActive().orElseThrow(() -> new IllegalStateException("no active index generation"));
    }

    /** Generations the indexer keeps complete, the active one first. */
    public List<IndexGeneration> writable() {
        active();
        return generations.findAll().stream().filter(g -> g.status().writable())
                .sorted(Comparator.comparing(IndexGeneration::status)).toList();
    }

    public List<Progress> progress() {
        IndexGeneration active = active();
        return generations.findAll().stream().map(g -> g.status().writable()
                ? new Progress(g, g.spec().equals(configured), index.countByStatus(g.id()),
                        index.countMissingVectors(g.id()),
                        index.behind(g.id(), active.id()))
                : new Progress(g, g.spec().equals(configured), Map.of(), Map.of(), List.of())).toList();
    }

    /**
     * Starts building an index with the configured rules and settings. Repeating the call is harmless: it returns
     * the generation being built and retries what FAILED there.
     */
    public Rebuild rebuild(String operator) {
        active();
        Rebuild result = tx.execute(status -> {
            List<IndexGeneration> all = generations.lockAll();
            IndexGeneration active = find(all, GenerationStatus.ACTIVE).orElseThrow();
            if (active.spec().equals(configured)) {
                return new Rebuild(Rebuild.Outcome.UP_TO_DATE, active);
            }
            Optional<IndexGeneration> standby = find(all, GenerationStatus.STANDBY);
            if (standby.isPresent()) {
                if (!standby.get().spec().equals(configured)) {
                    // Never delete the rollback copy as a side effect: its removal is the operator's decision.
                    throw new BusinessException(KnowledgeErrorCode.INDEX_STANDBY_EXISTS, "Index generation "
                            + standby.get().id() + " is kept as standby with other settings; drop it first");
                }
                return new Rebuild(Rebuild.Outcome.RESUMED, standby.get());
            }
            int id = all.getLast().id() + 1;
            var created = new IndexGeneration(id, GenerationStatus.STANDBY, configured,
                    properties.vectorCollectionName() + "_g" + id, properties.keywordIndexName() + "-g" + id, operator,
                    clock.instant(), null, null, null, null, null);
            generations.insert(created);
            return new Rebuild(Rebuild.Outcome.STARTED, created);
        });
        if (result.outcome() == Rebuild.Outcome.RESUMED) {
            // After the transaction: the indexer locks state rows before generation rows, so doing both here could
            // deadlock with it.
            index.requeueFailed(result.generation().id(), clock.instant());
        }
        log.info("Index rebuild by {}: {} generation {}", operator, result.outcome(), result.generation().id());
        return result;
    }

    /**
     * Makes a standby generation answer searches; the current one becomes the standby. Refused while the target
     * lacks a document, or holds an older version of one, that searches can find now, or still lacks vectors of one.
     */
    public IndexGeneration activate(int id, String operator) {
        active();
        tx.executeWithoutResult(status -> {
            List<IndexGeneration> all = generations.lockAll();
            IndexGeneration target = byId(all, id);
            if (target.status() == GenerationStatus.ACTIVE) {
                return;
            }
            if (target.status() != GenerationStatus.STANDBY) {
                throw new BusinessException(KnowledgeErrorCode.INDEX_GENERATION_STATE,
                        "Index generation " + id + " is " + target.status());
            }
            IndexGeneration active = find(all, GenerationStatus.ACTIVE).orElseThrow();
            List<String> behind = index.behind(id, active.id());
            if (!behind.isEmpty()) {
                throw new BusinessException(KnowledgeErrorCode.INDEX_GENERATION_BEHIND, "Index generation " + id
                        + " lacks the current version or vectors of " + behind.size() + " document(s), e.g. "
                        + String.join(", ", behind.subList(0, Math.min(5, behind.size()))));
            }
            generations.activate(id, operator, clock.instant());
            log.info("Searches switched from index generation {} to {} by {}", active.id(), id, operator);
        });
        return byId(generations.findAll(), id);
    }

    /** Gives up the standby generation. The indexer deletes its collection and index, see {@link #finishDrops}. */
    public IndexGeneration drop(int id, String operator) {
        active();
        tx.executeWithoutResult(status -> {
            IndexGeneration target = byId(generations.lockAll(), id);
            if (target.status() == GenerationStatus.ACTIVE) {
                throw new BusinessException(KnowledgeErrorCode.INDEX_GENERATION_STATE,
                        "Index generation " + id + " answers searches; switch to another one first");
            }
            if (target.status() == GenerationStatus.STANDBY) {
                generations.markDropping(id, operator, clock.instant());
                log.info("Index generation {} is being dropped by {}", id, operator);
            }
        });
        return byId(generations.findAll(), id);
    }

    /**
     * Deletes the stores of DROPPING generations. Nobody writes them any more: every write holds a lock that keeps
     * the generation from becoming DROPPING, and is refused afterwards. The grace period is for searches: one that
     * read the active generation just before the switch still needs its stores, in whichever instance it runs. A
     * store that is down is tried again on the next run.
     */
    void finishDrops() {
        for (IndexGeneration g : generations.findAll()) {
            if (g.status() != GenerationStatus.DROPPING
                    || clock.instant().isBefore(g.dropRequestedAt().plus(properties.dropGrace()))) {
                continue;
            }
            try {
                stores.target(g).stores().forEach(ChunkStore::drop);
            } catch (IndexUnavailableException e) {
                log.warn("Index generation {} not dropped yet ({}): {}", g.id(), e.errorCode(), e.getMessage());
                continue;
            }
            index.deleteGeneration(g.id());
            generations.markDropped(g.id(), clock.instant());
            stores.forget(g.id());
            log.info("Index generation {} dropped: collection {} and index {}", g.id(), g.vectorCollection(),
                    g.keywordIndex());
        }
    }

    private static Optional<IndexGeneration> find(List<IndexGeneration> all, GenerationStatus status) {
        return all.stream().filter(g -> g.status() == status).findFirst();
    }

    private static IndexGeneration byId(List<IndexGeneration> all, int id) {
        return all.stream().filter(g -> g.id() == id).findFirst()
                .orElseThrow(() -> new BusinessException(KnowledgeErrorCode.INDEX_GENERATION_NOT_FOUND));
    }
}
