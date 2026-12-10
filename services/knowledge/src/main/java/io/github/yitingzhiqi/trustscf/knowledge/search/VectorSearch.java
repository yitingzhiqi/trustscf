package io.github.yitingzhiqi.trustscf.knowledge.search;

import java.util.List;

/** Nearest chunks to a query vector (Milvus, ADR-0007). Throws {@code IndexUnavailableException} when down. */
public interface VectorSearch {

    /** Best first, at most {@code limit}. */
    List<VectorHit> searchVectors(float[] vector, int limit, SearchFilter filter);
}
