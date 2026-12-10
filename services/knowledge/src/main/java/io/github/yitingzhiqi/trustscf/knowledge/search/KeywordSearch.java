package io.github.yitingzhiqi.trustscf.knowledge.search;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * BM25 search over chunk text, section and title, and lookup of chunks by id (Elasticsearch, ADR-0007). Chunk
 * text lives only here, so vector-only hits are completed from {@link #fetch}. Throws
 * {@code IndexUnavailableException} when down.
 */
public interface KeywordSearch {

    /** Best first, at most {@code limit}. */
    List<KeywordHit> searchKeywords(String query, int limit, SearchFilter filter);

    /** The chunks that still exist among {@code chunkIds}; missing ones are left out. */
    Map<String, StoredChunk> fetch(Collection<String> chunkIds);
}
