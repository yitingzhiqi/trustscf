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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Chunks, embeds and indexes PENDING versions (T204, ADR-0016). Like anchoring, the version row is its own
 * outbox entry: an indexer claims it with a lease, works, and records INDEXED, SUPERSEDED, FAILED or the next
 * attempt. Every write is keyed by chunk id, so a crash or a second run only overwrites the same chunks.
 *
 * <p>Steps for one version:
 * <ol>
 *   <li>Skip it (SUPERSEDED) if the document already has a newer version that is or will be indexed.</li>
 *   <li>Read the original from S3 and check its SHA-256 against the recorded hash: a missing or altered original
 *       is FAILED and never indexed, so answers can only quote what is anchored on chain.</li>
 *   <li>Chunk it, then per slice: embed through {@link ModelClient}, write to every {@link ChunkStore}, renew
 *       the lease.</li>
 *   <li>Remove left-over chunks of this version and every chunk of older versions.</li>
 *   <li>Check once more for a newer version (it may have been imported meanwhile): if there is one, remove this
 *       version's chunks again and mark it SUPERSEDED; otherwise mark it INDEXED and older ones SUPERSEDED.</li>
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

    public IndexDispatcher(IndexRepository index, DocumentRepository versions, ObjectStore originals,
            ModelClient model, List<ChunkStore> stores, MarkdownChunker chunker, int dimensions, int sliceSize,
            Duration lease, Duration initialBackoff, Duration maxBackoff, Clock clock) {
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
        if (!index.claim(state.versionId(), now, now.plus(lease))) {
            return current(state);
        }
        int attempt = state.attempts() + 1;
        try {
            run(state, attempt);
        } catch (ModelClientException e) {
            retry(state, attempt, "MODEL_" + e.kind().name(), e.getMessage());
        } catch (IndexUnavailableException e) {
            retry(state, attempt, e.errorCode(), e.getMessage());
        } catch (StorageUnavailableException e) {
            retry(state, attempt, "STORAGE_UNAVAILABLE", e.getMessage());
        } catch (RuntimeException e) {
            log.error("Indexing document {} v{} failed unexpectedly", state.docId(), state.version(), e);
            retry(state, attempt, "INDEX_ERROR", e.getClass().getSimpleName());
        }
        return current(state);
    }

    private void run(IndexState state, int attempt) {
        String docId = state.docId();
        int version = state.version();
        if (index.hasNewerVersion(docId, version)) {
            index.markSuperseded(state.versionId(), attempt);
            log.info("Document {} v{} skipped: a newer version is indexed instead", docId, version);
            return;
        }
        DocumentVersion v = versions.findById(state.versionId()).orElseThrow();
        Optional<byte[]> original = originals.get(v.objectKey());
        if (original.isEmpty()) {
            index.markFailed(state.versionId(), attempt, "ORIGINAL_MISSING");
            log.warn("Document {} v{} not indexed: the original is missing from the object store", docId, version);
            return;
        }
        if (!Digest.sha256(original.get()).toHex().equals(v.contentHash())) {
            index.markFailed(state.versionId(), attempt, "CONTENT_MISMATCH");
            log.warn("Document {} v{} not indexed: the original no longer matches its recorded hash", docId, version);
            return;
        }
        List<Chunk> chunks = chunker.chunk(docId, version, new String(original.get(), StandardCharsets.UTF_8));
        for (ChunkStore store : stores) {
            store.ensureReady();
        }
        for (int from = 0; from < chunks.size(); from += sliceSize) {
            List<Chunk> slice = chunks.subList(from, Math.min(from + sliceSize, chunks.size()));
            List<float[]> vectors = model.embed(new EmbeddingRequest(
                    slice.stream().map(c -> embeddingInput(v, c)).toList(), dimensions)).vectors();
            var batch = new ChunkBatch(v, slice, vectors);
            for (ChunkStore store : stores) {
                store.upsert(batch);
            }
            if (!index.renewLease(state.versionId(), clock.instant().plus(lease))) {
                // A newer version superseded this one meanwhile; take back what was written.
                deleteVersion(docId, version);
                return;
            }
        }
        for (ChunkStore store : stores) {
            store.deleteFromSeq(docId, version, chunks.size());
            store.deleteOlderThan(docId, version);
        }
        if (index.hasNewerVersion(docId, version)) {
            deleteVersion(docId, version);
            index.markSuperseded(state.versionId(), attempt);
            log.info("Document {} v{} overtaken by a newer version while indexing; removed", docId, version);
            return;
        }
        index.markIndexed(state.versionId(), attempt, chunks.size(), clock.instant());
        int superseded = index.supersedeOlder(docId, version);
        log.info("Document {} v{} indexed: {} chunks; {} older version(s) superseded", docId, version, chunks.size(),
                superseded);
    }

    /**
     * What is embedded: title and heading path give a short chunk its context ("付款方式" alone says little),
     * the stored chunk text stays exactly the original's characters.
     */
    public static String embeddingInput(DocumentVersion v, Chunk c) {
        List<String> path = c.sectionPath();
        // The top heading is usually the title itself; say it once.
        if (!path.isEmpty() && path.getFirst().equals(v.title())) {
            path = path.subList(1, path.size());
        }
        String context = path.isEmpty() ? v.title() : v.title() + " / " + String.join(" / ", path);
        return context + "\n" + c.text();
    }

    private void deleteVersion(String docId, int version) {
        for (ChunkStore store : stores) {
            store.deleteVersion(docId, version);
        }
    }

    private void retry(IndexState state, int attempt, String code, String message) {
        Instant next = clock.instant().plus(backoff.after(attempt));
        index.markRetry(state.versionId(), attempt, next, code);
        log.warn("Indexing document {} v{} failed ({}), attempt {}; next try at {}: {}", state.docId(),
                state.version(), code, attempt, next, message);
    }

    private IndexState current(IndexState state) {
        return index.findById(state.versionId()).orElse(state);
    }
}
