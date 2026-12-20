package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The same fixed vectors as flink-jobs' MerkleTreeTest: both copies of ADR-0012's tree must agree. */
class MerkleTreeTest {

    private static final HexFormat HEX = HexFormat.of();

    private static byte[] leaf(String s) {
        return MerkleTree.leafHash(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void matchesTheVectorsPinnedInFlinkJobs() {
        assertThat(HEX.formatHex(leaf("a")))
                .isEqualTo("022a6979e6dab7aa5ae4c3e5e45f7e977112a7e63593820dbec1ec738a24f93c");
        assertThat(HEX.formatHex(MerkleTree.root(List.of(leaf("a"), leaf("b"), leaf("c")))))
                .isEqualTo("36642e73c2540ab121e3a6bf9545b0a24982cd830eb13d3cd19de3ce6c021ec1");
    }

    @Test
    void oddLastNodeIsPromotedNotDuplicated() {
        var a = leaf("a");
        var b = leaf("b");
        var c = leaf("c");
        assertThat(MerkleTree.root(List.of(a, b, c))).isEqualTo(MerkleTree.nodeHash(MerkleTree.nodeHash(a, b), c));
        assertThat(MerkleTree.root(List.of(a, b, c, c))).isNotEqualTo(MerkleTree.root(List.of(a, b, c)));
        assertThat(MerkleTree.root(List.of(a))).isEqualTo(a);
    }

    @Test
    void emptyTreeIsRejected() {
        assertThatThrownBy(() -> MerkleTree.root(List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
