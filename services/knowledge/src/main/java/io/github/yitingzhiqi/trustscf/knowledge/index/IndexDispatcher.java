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
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Chunks, embeds and indexes PENDING versions (T204, ADR-0016). Like anchoring, the version row is its own
 * outbox entry: an indexer claims it with a lease under a random token, works, and records INDEXED,
 * SUPERSEDED, FAILED or the next attempt. Renewal and every state change check the token, so an indexer whose
 * lease expired cannot interfere with the one that took over. Every write is keyed by chunk id, so a crash or a
 * second run only overwrites the same chunks.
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
 * <p>Model, Milvus, Elasticsearch and S3 outages leave the version PENDING with exponential backoff; they never
 * fail it, since they heal by themselves (a missing model key too, once it is added).
 */
public class IndexDispatcher {

    private static final Logger log = LoggerFactory.getLogger(IndexDispatcher.class);

    private final IndexRepository index;
    private final DocumentRepository versions;
    private final ObjectStore originals;
    private final ModelClient model;
    private final List<ChunkStore> stores;
    private final MarkdownChunker chunker;
    private final int dimensions;
    private final int sliceSize;
    private final Duration lease;
    private final AnchorBackoff backoff;
    private final Clock clock;
    private final TransactionOperations tx;

    public IndexDispatcher(IndexRepository index, DocumentRepository versions, ObjectStore originals,
            ModelClient model, List<ChunkStore> stores, MarkdownChunker chunker, int dimensions, int sliceSize,
            Duration lease, Duration initialBackoff, Duration maxBackoff, Clock clock, TransactionOperations tx) {
        if (sliceSize < 1) {
            throw new IllegalArgumentException("sliceSize must be positive");
        }
        this.index = index;
        this.versions = versions;
        this.originals = originals;
        this.model = model;
        this.stores = List.copyOf(stores);
        this.chunker = chunker;
        this.dimensions = dimensions;
        this.sliceSize = sliceSize;
        this.lease = lease;
        this.backoff = new AnchorBackoff(initialBackoff, maxBackoff);
        this.clock = clock;
        this.tx = tx;
    }

    /** Indexes up to {@code limit} due versions; returns how many were due. */
    public int indexDue(int limit) {
        var due = index.findDue(clock.instant(), limit);
        for (IndexState state : due) {
            index(state);
        }
        return due.size();
    }

    /** Indexes one version if it is still PENDING and due, and returns its state afterwards. */
    public IndexState index(IndexState state) {
        Instant now = clock.instant();
        String token = UUID.randomUUID().toString();
        if (!index.claim(state.versionId(), now, now.plus(lease), token)) {
            return current(state);
        }
        int attempt = state.attempts() + 1;
        try {
            run(state, token, attempt);
        } catch (ModelClientException e) {
            retry(state, token, attempt, "MODEL_" + e.kind().name(), e.getMessage());
        } catch (IndexUnavailableException e) {
            retry(state, token, attempt, e.errorCode(), e.getMessage());
        } catch (StorageUnavailableException e) {
            retry(state, token, attempt, "STORAGE_UNAVAILABLE", e.getMessage());
        } catch (RuntimeException e) {
            log.error("Indexing document {} v{} failed unexpectedly", state.docId(), state.version(), e);
            retry(state, token, attempt, "INDEX_ERROR", e.getClass().getSimpleName());
        }
        return current(state);
    }

    private void run(IndexState state, String token, int attempt) {
        String docId = state.docId();
        int version = state.version();
        if (index.hasNewerIndexed(docId, version)) {
            // Fast path; supersede() checks again under the document lock.
            locked(docId, () -> supersede(state, token, attempt));
            return;
        }
        DocumentVersion v = versions.findById(state.versionId()).orElseThrow();
        Optional<byte[]> original = originals.get(v.objectKey());
        if (original.isEmpty()) {
            index.markFailed(state.versionId(), token, attempt, "ORIGINAL_MISSING");
            log.warn("Document {} v{} not indexed: the original is missing from the object store", docId, version);
            return;
        }
        if (!Digest.sha256(original.get()).toHex().equals(v.contentHash())) {
            index.markFailed(state.versionId(), token, attempt, "CONTENT_MISMATCH");
            log.warn("Document {} v{} not indexed: the original no longer matches its recorded hash", docId, version);
            return;
        }
        String text = new String(original.get(), StandardCharsets.UTF_8);
        List<Chunk> chunks = chunker.chunk(docId, version, text);
        DocumentLead lead = chunker.lead(text, v.title());
        for (ChunkStore store : stores) {
            store.ensureReady();
        }
        for (int from = 0; from < chunks.size(); from += sliceSize) {
            List<Chunk> slice = chunks.subList(from, Math.min(from + sliceSize, chunks.size()));
            List<float[]> vectors = model.embed(new EmbeddingRequest(
                    slice.stream().map(c -> embeddingInput(v, c, lead)).toList(), dimensions)).vectors();
            var batch = new ChunkBatch(v, slice, vectors, lead);
            for (ChunkStore store : stores) {
                store.upsert(batch);
            }
            if (!index.renewLease(state.versionId(), token, clock.instant().plus(lease))) {
                // Another indexer took over after our lease expired. What we wrote are the same chunks under the
                // same ids as it writes; it publishes or removes them, we must not touch anything.
                log.warn("Document {} v{}: lease lost while indexing; leaving it to the indexer that took over",
                        docId, version);
                return;
            }
        }
        locked(docId, () -> publish(state, token, attempt, chunks.size()));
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

    /** Under the document lock: makes this version the searchable one, or supersedes it. */
    private void publish(IndexState state, String token, int attempt, int chunkCount) {
        String docId = state.docId();
        int version = state.version();
        if (!index.holdsLease(state.versionId(), token)) {
            log.warn("Document {} v{}: lease lost before publishing; leaving it to the indexer that took over", docId,
                    version);
            return;
        }
        if (index.hasNewerIndexed(docId, version)) {
            supersede(state, token, attempt);
            return;
        }
        // Only now, with this version's chunks complete, does the previous version stop being searchable.
        for (ChunkStore store : stores) {
            store.deleteFromSeq(docId, version, chunkCount);
            store.deleteOlderThan(docId, version);
        }
        index.markIndexed(state.versionId(), token, attempt, chunkCount, clock.instant());
        int superseded = index.supersedeOlderIndexed(docId, version);
        log.info("Document {} v{} indexed: {} chunks; {} older version(s) superseded", docId, version, chunkCount,
                superseded);
    }

    /** Under the document lock: a newer version is INDEXED, so this one's chunks go (if any were written). */
    private void supersede(IndexState state, String token, int attempt) {
        if (!index.holdsLease(state.versionId(), token) || !index.hasNewerIndexed(state.docId(), state.version())) {
            return;
        }
        for (ChunkStore store : stores) {
            store.deleteVersion(state.docId(), state.version());
        }
        index.markSuperseded(state.versionId(), token, attempt);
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

    private void retry(IndexState state, String token, int attempt, String code, String message) {
        Instant next = clock.instant().plus(backoff.after(attempt));
        index.markRetry(state.versionId(), token, attempt, next, code);
        log.warn("Indexing document {} v{} failed ({}), attempt {}; next try at {}: {}", state.docId(),
                state.version(), code, attempt, next, message);
    }

    private IndexState current(IndexState state) {
        return index.findById(state.versionId()).orElse(state);
    }
}
