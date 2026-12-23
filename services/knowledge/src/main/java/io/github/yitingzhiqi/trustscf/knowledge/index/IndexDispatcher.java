package io.github.yitingzhiqi.trustscf.knowledge.index;

import io.github.yitingzhiqi.trustscf.common.ai.EmbeddingRequest;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException;
import io.github.yitingzhiqi.trustscf.knowledge.anchor.AnchorBackoff;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.knowledge.storage.ObjectStore;
import io.github.yitingzhiqi.trustscf.knowledge.storage.StorageUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Chunks, embeds and indexes PENDING versions (T204, ADR-0016). Like anchoring, the version's state row is
 * the outbox entry: an indexer claims it with a lease under a random token, works, and records INDEXED,
 * SUPERSEDED, FAILED or the next attempt. Renewal and every state change check the token, so an indexer whose
 * lease expired cannot interfere with the one that took over. Every write is keyed by chunk id, so a crash or a
 * second run only overwrites the same chunks.
 *
 * <p>Every generation the index has is filled the same way, each with its own chunker, vector size and stores
 * ({@link IndexTarget}, ADR-0041). A version is indexed once per generation, and "newer" below always means newer in
 * the same generation.
 *
 * <p>Steps for one version:
 * <ol>
 *   <li>If a newer version of the document is already INDEXED, this one is SUPERSEDED (anything it wrote before
 *       is removed).</li>
 *   <li>Read the original from S3 and check its SHA-256 against the recorded hash: a missing or altered original
 *       is FAILED and never indexed, so answers can only quote what is anchored on chain.</li>
 *   <li>Chunk it, then per slice: embed through {@link ModelClient}, write to every {@link ChunkStore}, renew
 *       the lease. A lost lease stops the indexer without touching anything.</li>
 *   <li>Publish under a lock on the document's rows: if a newer version got INDEXED meanwhile, remove this
 *       version's chunks and supersede it; otherwise remove left-over chunks of this version and all chunks of
 *       older versions, mark it INDEXED and older INDEXED versions SUPERSEDED. So a document always keeps its last
 *       indexed version searchable until a newer one is completely written.</li>
 * </ol>
 *
 * <p>With a backup embedding model (ADR-0047) every chunk gets a vector from each model, in separate collections. A
 * version is published as soon as one of them has it; the other collection is filled once its model works again.
 *
 * <p>Model, Milvus, Elasticsearch and S3 outages leave the version PENDING with exponential backoff; they never
 * fail it, since they heal by themselves (a missing model key too, once it is added).
 */
public class IndexDispatcher {

    private static final Logger log = LoggerFactory.getLogger(IndexDispatcher.class);

    private final IndexRepository index;
    private final DocumentRepository versions;
    private final ObjectStore originals;
    private final ModelClient model;
    private final IndexGenerationRepository generations;
    private final int sliceSize;
    private final Duration lease;
    private final AnchorBackoff backoff;
    private final Clock clock;
    private final TransactionOperations tx;
    private final ModelPauses pauses;

    public IndexDispatcher(IndexRepository index, DocumentRepository versions, ObjectStore originals,
            ModelClient model, IndexGenerationRepository generations, int sliceSize, Duration lease,
            Duration initialBackoff, Duration maxBackoff, Clock clock, TransactionOperations tx,
            ModelPauses pauses) {
        if (sliceSize < 1) {
            throw new IllegalArgumentException("sliceSize must be positive");
        }
        this.index = index;
        this.versions = versions;
        this.originals = originals;
        this.model = model;
        this.generations = generations;
        this.sliceSize = sliceSize;
        this.lease = lease;
        this.backoff = new AnchorBackoff(initialBackoff, maxBackoff);
        this.clock = clock;
        this.tx = tx;
        this.pauses = pauses;
    }

    /** Indexes up to {@code limit} due versions into one generation; returns how many were due. */
    public int indexDue(IndexTarget target, int limit) {
        Instant now = clock.instant();
        index.enqueueMissing(target.generationId(), now);
        var due = index.findDue(target.generationId(), now, limit);
        for (IndexState state : due) {
            index(target, state);
        }
        return due.size();
    }

    /** Works on one version if it still has work and is due, and returns its state afterwards. */
    public IndexState index(IndexTarget target, IndexState state) {
        Instant now = clock.instant();
        String token = UUID.randomUUID().toString();
        if (!index.claim(target.generationId(), state.versionId(), now, now.plus(lease), token)) {
            return current(target, state);
        }
        int attempt = state.attempts() + 1;
        try {
            if (state.missingVectors() == null) {
                run(target, state, token, attempt);
            } else {
                addMissingVectors(target, state, token, attempt);
            }
        } catch (ModelClientException e) {
            retry(target, state, token, attempt, "MODEL_" + e.kind().name(), e.getMessage());
        } catch (IndexUnavailableException e) {
            retry(target, state, token, attempt, e.errorCode(), e.getMessage());
        } catch (StorageUnavailableException e) {
            retry(target, state, token, attempt, "STORAGE_UNAVAILABLE", e.getMessage());
        } catch (RuntimeException e) {
            log.error("Indexing document {} v{} failed unexpectedly", state.docId(), state.version(), e);
            retry(target, state, token, attempt, "INDEX_ERROR", e.getClass().getSimpleName());
        }
        return current(target, state);
    }

    /** The recorded original, or why it must not be indexed. */
    private record Original(DocumentVersion version, String text, String problem) {
    }

    private Original original(IndexState state) {
        DocumentVersion v = versions.findById(state.versionId()).orElseThrow();
        Optional<byte[]> original = originals.get(v.objectKey());
        if (original.isEmpty()) {
            log.warn("Document {} v{} not indexed: the original is missing from the object store", state.docId(),
                    state.version());
            return new Original(v, null, "ORIGINAL_MISSING");
        }
        if (!Digest.sha256(original.get()).toHex().equals(v.contentHash())) {
            log.warn("Document {} v{} not indexed: the original no longer matches its recorded hash", state.docId(),
                    state.version());
            return new Original(v, null, "CONTENT_MISMATCH");
        }
        return new Original(v, new String(original.get(), StandardCharsets.UTF_8), null);
    }

    private void run(IndexTarget target, IndexState state, String token, int attempt) {
        String docId = state.docId();
        int version = state.version();
        if (index.hasNewerIndexed(target.generationId(), docId, version)) {
            // Fast path; supersede() checks again under the document lock.
            locked(docId, () -> supersede(target, state, token, attempt));
            return;
        }
        Original original = original(state);
        if (original.problem() != null) {
            index.markFailed(target.generationId(), state.versionId(), token, attempt, original.problem());
            return;
        }
        DocumentVersion v = original.version();
        List<Chunk> chunks = target.chunker().chunk(docId, version, original.text());
        DocumentLead lead = target.chunker().lead(original.text(), v.title());
        // Before paying for vectors, so that a store that is down costs nothing.
        if (!whileWritable(target, () -> target.stores().forEach(ChunkStore::ensureReady))) {
            logDropped(target, state);
            return;
        }
        Set<VectorSide> missing = EnumSet.noneOf(VectorSide.class);
        for (int from = 0; from < chunks.size(); from += sliceSize) {
            List<Chunk> slice = chunks.subList(from, Math.min(from + sliceSize, chunks.size()));
            Map<IndexTarget.Vectors, List<float[]>> vectors = embed(target, state, token,
                    slice.stream().map(c -> embeddingInput(v, c, lead)).toList(), missing);
            if (!whileWritable(target, () -> {
                vectors.forEach((side, values) -> side.store().upsert(new ChunkBatch(v, slice, values, lead)));
                target.keywords().upsert(new ChunkBatch(v, slice, vectors.values().iterator().next(), lead));
            })) {
                logDropped(target, state);
                return;
            }
            if (!index.renewLease(target.generationId(), state.versionId(), token, clock.instant().plus(lease))) {
                // Another indexer took over after our lease expired. What we wrote are the same chunks under the
                // same ids as it writes; it publishes or removes them, we must not touch anything.
                log.warn("Document {} v{}: lease lost while indexing; leaving it to the indexer that took over",
                        docId, version);
                return;
            }
        }
        // The generation before the document's rows: a switch waits for this publication or comes first (ADR-0041).
        if (!whileWritable(target, () -> {
            index.lockDocument(docId);
            publish(target, state, token, attempt, chunks.size(), missing.stream().findFirst().orElse(null));
        })) {
            logDropped(target, state);
        }
    }

    /**
     * Embeds one slice with every model that still works for this version (ADR-0047). A model that fails is added to
     * {@code missing} and not asked again for this version; its vectors are added later. Only when no model is left
     * does the failure reach the caller and the version waits, as it always does with a single model.
     */
    private Map<IndexTarget.Vectors, List<float[]>> embed(IndexTarget target, IndexState state, String token,
            List<String> texts, Set<VectorSide> missing) {
        List<IndexTarget.Vectors> open = target.vectors().stream().filter(v -> !missing.contains(v.side())).toList();
        boolean anyReady = open.stream().anyMatch(v -> !pauses.paused(v.model()));
        Map<IndexTarget.Vectors, List<float[]>> vectors = new LinkedHashMap<>();
        ModelClientException failure = null;
        for (IndexTarget.Vectors side : open) {
            if (anyReady && pauses.paused(side.model())) {
                missing.add(side.side());
                continue;
            }
            try {
                vectors.put(side, embed(target, side, texts));
            } catch (ModelClientException e) {
                failure = failure == null ? e : failure;
                missing.add(side.side());
                // The model may have used up most of the lease before it failed. A lost lease shows after the slice.
                index.renewLease(target.generationId(), state.versionId(), token, clock.instant().plus(lease));
                log.warn("Document {} v{}: no {} vectors for now, {} failed ({})", state.docId(), state.version(),
                        side.side(), side.model(), e.kind());
            }
        }
        if (vectors.isEmpty()) {
            throw failure;
        }
        return vectors;
    }

    private List<float[]> embed(IndexTarget target, IndexTarget.Vectors side, List<String> texts) {
        try {
            List<float[]> vectors = model.embed(new EmbeddingRequest(texts, target.dimensions(), side.model()))
                    .vectors();
            pauses.succeeded(side.model());
            return vectors;
        } catch (ModelClientException e) {
            pauses.failed(side.model());
            throw e;
        }
    }

    /**
     * Completes a version that was published while one model was down. It stays searchable all the time; only the
     * collection of that model is written.
     */
    private void addMissingVectors(IndexTarget target, IndexState state, String token, int attempt) {
        IndexTarget.Vectors side = target.vectors().stream().filter(v -> v.side() == state.missingVectors())
                .findFirst().orElseThrow();
        if (pauses.paused(side.model())) {
            // Just failed for another document: no attempt, so no longer backoff either.
            index.markRetry(target.generationId(), state.versionId(), token, state.attempts(),
                    pauses.until(side.model()), "MODEL_PAUSED");
            return;
        }
        Original original = original(state);
        if (original.problem() != null) {
            retry(target, state, token, attempt, original.problem(), "the original cannot be used");
            return;
        }
        DocumentVersion v = original.version();
        List<Chunk> chunks = target.chunker().chunk(state.docId(), state.version(), original.text());
        DocumentLead lead = target.chunker().lead(original.text(), v.title());
        boolean held = true;
        for (int from = 0; held && from < chunks.size(); from += sliceSize) {
            List<Chunk> slice = chunks.subList(from, Math.min(from + sliceSize, chunks.size()));
            List<float[]> vectors = embed(target, side, slice.stream().map(c -> embeddingInput(v, c, lead)).toList());
            if (!whileWritable(target, () -> {
                side.store().ensureReady();
                side.store().upsert(new ChunkBatch(v, slice, vectors, lead));
            })) {
                logDropped(target, state);
                return;
            }
            held = index.renewLease(target.generationId(), state.versionId(), token, clock.instant().plus(lease));
        }
        if (!whileWritable(target, () -> {
            index.lockDocument(state.docId());
            if (index.holdsLease(target.generationId(), state.versionId(), token)) {
                side.store().deleteFromSeq(state.docId(), state.version(), chunks.size());
                side.store().deleteOlderThan(state.docId(), state.version());
                index.markVectorsAdded(target.generationId(), state.versionId(), token, attempt);
                log.info("Document {} v{}: missing {} vectors added", state.docId(), state.version(), side.side());
            } else if (current(target, state).status() == IndexStatus.SUPERSEDED) {
                // A newer version was published meanwhile and removed older chunks before we wrote ours.
                side.store().deleteVersion(state.docId(), state.version());
            }
        })) {
            logDropped(target, state);
        }
    }

    /**
     * Runs {@code step} while the generation cannot be switched or dropped; false, without running it, when it is
     * already being dropped. Every write that could create a collection or index goes through here: however long a
     * writer was stuck before, it cannot bring back the stores of a dropped generation (ADR-0041).
     */
    private boolean whileWritable(IndexTarget target, Runnable step) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!generations.lockWritable(target.generationId())) {
                return false;
            }
            step.run();
            return true;
        }));
    }

    /** Nothing to clean up: the stores and state rows of the generation are deleted as a whole. */
    private static void logDropped(IndexTarget target, IndexState state) {
        log.info("Document {} v{}: index generation {} is being dropped, giving up", state.docId(), state.version(),
                target.generationId());
    }

    /**
     * Runs {@code step} in a transaction that holds the row locks of every version of the document, so that
     * publishing this version and superseding or removing another never interleave (ADR-0016). Store calls inside
     * it are idempotent deletes; when one fails the transaction rolls back and the version is retried.
     */
    private void locked(String docId, Runnable step) {
        tx.executeWithoutResult(status -> {
            index.lockDocument(docId);
            step.run();
        });
    }

    /** Under the generation and document locks: makes this version the searchable one, or supersedes it. */
    private void publish(IndexTarget target, IndexState state, String token, int attempt, int chunkCount,
            VectorSide missing) {
        String docId = state.docId();
        int version = state.version();
        if (!index.holdsLease(target.generationId(), state.versionId(), token)) {
            log.warn("Document {} v{}: lease lost before publishing; leaving it to the indexer that took over", docId,
                    version);
            return;
        }
        if (index.hasNewerIndexed(target.generationId(), docId, version)) {
            supersede(target, state, token, attempt);
            return;
        }
        // Only now, with this version's chunks complete, does the previous version stop being searchable.
        for (ChunkStore store : target.stores()) {
            store.deleteFromSeq(docId, version, chunkCount);
            store.deleteOlderThan(docId, version);
        }
        index.markIndexed(target.generationId(), state.versionId(), token, attempt, chunkCount, clock.instant(),
                missing, clock.instant().plus(backoff.after(attempt)));
        int superseded = index.supersedeOlderIndexed(target.generationId(), docId, version);
        log.info("Document {} v{} indexed: {} chunks; {} older version(s) superseded", docId, version, chunkCount,
                superseded);
    }

    /** Under the document lock: a newer version is INDEXED, so this one's chunks go (if any were written). */
    private void supersede(IndexTarget target, IndexState state, String token, int attempt) {
        if (!index.holdsLease(target.generationId(), state.versionId(), token)
                || !index.hasNewerIndexed(target.generationId(), state.docId(), state.version())) {
            return;
        }
        for (ChunkStore store : target.stores()) {
            store.deleteVersion(state.docId(), state.version());
        }
        index.markSuperseded(target.generationId(), state.versionId(), token, attempt);
        log.info("Document {} v{} superseded: a newer version is indexed", state.docId(), state.version());
    }

    /**
     * What is embedded: title and heading path give a short chunk its context ("付款方式" alone says little), and
     * the document's opening says whose document it is (ADR-0019), unless the chunk already contains it. The
     * stored chunk text stays exactly the original's characters.
     */
    public static String embeddingInput(DocumentVersion v, Chunk c, DocumentLead lead) {
        List<String> path = c.sectionPath();
        // The top heading is usually the title itself; say it once.
        if (!path.isEmpty() && path.getFirst().equals(v.title())) {
            path = path.subList(1, path.size());
        }
        String context = path.isEmpty() ? v.title() : v.title() + " / " + String.join(" / ", path);
        if (lead.isEmpty() || lead.coveredBy(c)) {
            return context + "\n" + c.text();
        }
        return context + "\n" + DocumentLead.LABEL + lead.text() + "\n" + c.text();
    }

    private void retry(IndexTarget target, IndexState state, String token, int attempt, String code,
            String message) {
        Instant next = clock.instant().plus(backoff.after(attempt));
        index.markRetry(target.generationId(), state.versionId(), token, attempt, next, code);
        log.warn("Indexing document {} v{} failed ({}), attempt {}; next try at {}: {}", state.docId(),
                state.version(), code, attempt, next, message);
    }

    private IndexState current(IndexTarget target, IndexState state) {
        return index.findById(target.generationId(), state.versionId()).orElse(state);
    }
}
