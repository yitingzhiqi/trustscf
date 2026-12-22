package io.github.yitingzhiqi.trustscf.knowledge.index;

/**
 * Where chunks are searched from (ADR-0016): Milvus holds the vectors, Elasticsearch the text for BM25. Every
 * write is keyed by {@link Chunk#chunkId()}, so repeating a write overwrites and never duplicates. Every
 * method throws {@link IndexUnavailableException} when the store cannot be reached or refuses the call.
 */
public interface ChunkStore {

    /** Short name for logs and error codes, e.g. {@code milvus}. */
    String name();

    /** Creates the collection or index on first use; cheap once it exists. */
    void ensureReady();

    /** Writes the chunks under their ids, replacing what those ids held. */
    void upsert(ChunkBatch batch);

    /** Removes chunks of {@code version} from {@code fromSeq} on: left over when a re-index yields fewer. */
    void deleteFromSeq(String docId, int version, int fromSeq);

    /** Removes every chunk of versions older than {@code version}: only the latest version is searchable. */
    void deleteOlderThan(String docId, int version);

    /** Removes every chunk of exactly this version: used when a newer version overtook it while indexing. */
    void deleteVersion(String docId, int version);

    /** Deletes the whole collection or index; does nothing when it is already gone (T617). */
    void drop();
}
