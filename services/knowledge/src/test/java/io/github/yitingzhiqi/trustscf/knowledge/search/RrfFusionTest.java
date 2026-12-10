package io.github.yitingzhiqi.trustscf.knowledge.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import io.github.yitingzhiqi.trustscf.knowledge.search.RrfFusion.Fused;
import java.util.List;
import org.junit.jupiter.api.Test;

class RrfFusionTest {

    @Test
    void scoresAreSumsOfReciprocalRanks() {
        List<Fused> fused = RrfFusion.fuse(60, List.of("a", "b"), List.of("b", "c"));

        assertThat(fused).extracting(Fused::chunkId).containsExactly("b", "a", "c");
        Fused b = fused.getFirst();
        assertThat(b.score()).isCloseTo(1.0 / 62 + 1.0 / 61, within(1e-12));
        assertThat(b.vectorRank()).isEqualTo(2);
        assertThat(b.keywordRank()).isEqualTo(1);
        assertThat(fused.get(1).keywordRank()).isNull();
        assertThat(fused.get(2).vectorRank()).isNull();
    }

    @Test
    void foundByBothBeatsTopOfOneWhenRanksAreClose() {
        // "x" is 3rd and 3rd; "v" is 1st in vectors only: 2/63 > 1/61.
        List<Fused> fused = RrfFusion.fuse(60, List.of("v", "w", "x"), List.of("k", "l", "x"));
        assertThat(fused.getFirst().chunkId()).isEqualTo("x");
    }

    @Test
    void tiesAreBrokenByBestRankThenByIdSoTheOrderIsDeterministic() {
        // a and k have equal scores and equal best rank: id decides. b (2nd) and l (2nd) likewise.
        List<Fused> fused = RrfFusion.fuse(60, List.of("k", "l"), List.of("a", "b"));
        assertThat(fused).extracting(Fused::chunkId).containsExactly("a", "k", "b", "l");
        assertThat(RrfFusion.fuse(60, List.of("a", "b"), List.of("k", "l"))).extracting(Fused::chunkId)
                .containsExactly("a", "k", "b", "l");
    }

    @Test
    void aRepeatedIdCountsOnlyAtItsBestPosition() {
        List<Fused> fused = RrfFusion.fuse(60, List.of("a", "a", "b"), List.of());
        assertThat(fused).extracting(Fused::chunkId).containsExactly("a", "b");
        assertThat(fused.get(1).vectorRank()).isEqualTo(3);
        assertThat(fused.getFirst().score()).isCloseTo(1.0 / 61, within(1e-12));
    }

    @Test
    void smallerKWeighsTheTopMore() {
        double topVsSecondAtK1 = 1.0 / 2 - 1.0 / 3;
        double topVsSecondAtK60 = 1.0 / 61 - 1.0 / 62;
        List<Fused> k1 = RrfFusion.fuse(1, List.of("a", "b"), List.of());
        assertThat(k1.get(0).score() - k1.get(1).score()).isCloseTo(topVsSecondAtK1, within(1e-12));
        assertThat(topVsSecondAtK1).isGreaterThan(topVsSecondAtK60);
    }

    @Test
    void emptyInputsAndBadK() {
        assertThat(RrfFusion.fuse(60, List.of(), List.of())).isEmpty();
        assertThatThrownBy(() -> RrfFusion.fuse(0, List.of("a"), List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
