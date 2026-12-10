package io.github.yitingzhiqi.trustscf.knowledge.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reciprocal Rank Fusion (Cormack et al., 2009): each list contributes {@code 1 / (k + rank)} for every item it
 * ranks, rank counted from 1. Only ranks matter, so cosine similarities and BM25 scores, which live on different
 * scales, never have to be normalised against each other. Done here because Elasticsearch's own {@code rrf}
 * retriever needs a paid licence (docs/retro/p1.md 4.1).
 */
public final class RrfFusion {

    private RrfFusion() {
    }

    /**
     * @param vectorRank 1-based rank in the vector list, or {@code null} when it was not there
     * @param keywordRank 1-based rank in the BM25 list, or {@code null}
     */
    public record Fused(String chunkId, double score, Integer vectorRank, Integer keywordRank) {

        int bestRank() {
            return Math.min(vectorRank == null ? Integer.MAX_VALUE : vectorRank,
                    keywordRank == null ? Integer.MAX_VALUE : keywordRank);
        }
    }

    /**
     * Fuses two rankings of chunk ids. Ties are broken by the better single rank, then by chunk id, so the order
     * is fully deterministic. An id repeated within one list counts only at its first (best) position.
     */
    public static List<Fused> fuse(int k, List<String> vectorIds, List<String> keywordIds) {
        if (k < 1) {
            throw new IllegalArgumentException("k must be positive");
        }
        Map<String, Integer> vector = ranks(vectorIds);
        Map<String, Integer> keyword = ranks(keywordIds);
        Map<String, Fused> fused = new LinkedHashMap<>();
        for (String id : vector.keySet()) {
            fused.put(id, fused(k, id, vector.get(id), keyword.get(id)));
        }
        for (String id : keyword.keySet()) {
            fused.putIfAbsent(id, fused(k, id, null, keyword.get(id)));
        }
        List<Fused> out = new ArrayList<>(fused.values());
        out.sort(Comparator.comparingDouble(Fused::score).reversed()
                .thenComparingInt(Fused::bestRank)
                .thenComparing(Fused::chunkId));
        return out;
    }

    private static Fused fused(int k, String id, Integer vectorRank, Integer keywordRank) {
        double score = 0;
        if (vectorRank != null) {
            score += 1.0 / (k + vectorRank);
        }
        if (keywordRank != null) {
            score += 1.0 / (k + keywordRank);
        }
        return new Fused(id, score, vectorRank, keywordRank);
    }

    private static Map<String, Integer> ranks(List<String> ids) {
        Map<String, Integer> ranks = new LinkedHashMap<>();
        for (int i = 0; i < ids.size(); i++) {
            ranks.putIfAbsent(ids.get(i), i + 1);
        }
        return ranks;
    }
}
