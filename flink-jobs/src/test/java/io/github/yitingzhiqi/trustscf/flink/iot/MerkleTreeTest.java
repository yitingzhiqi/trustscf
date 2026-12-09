package io.github.yitingzhiqi.trustscf.flink.iot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

class MerkleTreeTest {

    private static final HexFormat HEX = HexFormat.of();

    @Test
    void leafAndNodeHashesUseRfc6962Prefixes() throws Exception {
        byte[] data = "a".getBytes(StandardCharsets.UTF_8);
        assertThat(MerkleTree.leafHash(data)).isEqualTo(sha256(new byte[] {0x00, 'a'}));
        // Fixed vectors, computed independently (Python hashlib). Changing them invalidates every anchored root.
        assertThat(HEX.formatHex(MerkleTree.leafHash(data)))
                .isEqualTo("022a6979e6dab7aa5ae4c3e5e45f7e977112a7e63593820dbec1ec738a24f93c");
        List<byte[]> abc = List.of(MerkleTree.leafHash(data), MerkleTree.leafHash("b".getBytes(StandardCharsets.UTF_8)),
                MerkleTree.leafHash("c".getBytes(StandardCharsets.UTF_8)));
        assertThat(HEX.formatHex(MerkleTree.root(abc)))
                .isEqualTo("36642e73c2540ab121e3a6bf9545b0a24982cd830eb13d3cd19de3ce6c021ec1");
        byte[] l = MerkleTree.leafHash(data);
        byte[] r = MerkleTree.leafHash("b".getBytes(StandardCharsets.UTF_8));
        byte[] expected = sha256(concat(new byte[] {0x01}, l, r));
        assertThat(MerkleTree.nodeHash(l, r)).isEqualTo(expected);
    }

    @Test
    void singleLeafIsItsOwnRoot() {
        byte[] leaf = MerkleTree.leafHash(new byte[] {1});
        assertThat(MerkleTree.root(List.of(leaf))).isEqualTo(leaf);
    }

    @Test
    void oddLastNodeIsPromotedNotDuplicated() {
        List<byte[]> leaves = leaves(3);
        byte[] expected = MerkleTree.nodeHash(MerkleTree.nodeHash(leaves.get(0), leaves.get(1)), leaves.get(2));
        assertThat(MerkleTree.root(leaves)).isEqualTo(expected);

        // The Bitcoin-style duplicate would make [a, b, c] and [a, b, c, c] collide; here they differ.
        List<byte[]> withCopy = new ArrayList<>(leaves);
        withCopy.add(leaves.get(2));
        assertThat(MerkleTree.root(withCopy)).isNotEqualTo(MerkleTree.root(leaves));
    }

    @Test
    void matchesRfc6962MerkleTreeHashForEverySizeUpTo100() {
        for (int n = 1; n <= 100; n++) {
            List<byte[]> leaves = leaves(n);
            assertThat(MerkleTree.root(leaves)).as("n=%d", n).isEqualTo(rfc6962(leaves));
        }
    }

    @Test
    void orderMattersAndEveryLeafCounts() {
        List<byte[]> leaves = leaves(5);
        List<byte[]> swapped = new ArrayList<>(leaves);
        swapped.set(0, leaves.get(1));
        swapped.set(1, leaves.get(0));
        assertThat(MerkleTree.root(swapped)).isNotEqualTo(MerkleTree.root(leaves));
        assertThat(MerkleTree.root(leaves.subList(0, 4))).isNotEqualTo(MerkleTree.root(leaves));
    }

    @Test
    void emptyTreeIsRejected() {
        assertThatThrownBy(() -> MerkleTree.root(List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rootIsACopy() {
        List<byte[]> leaves = leaves(1);
        MerkleTree.root(leaves)[0] ^= 1;
        assertThat(MerkleTree.root(leaves)).isEqualTo(leaves.getFirst());
    }

    /** RFC 6962 section 2.1: split at the largest power of two smaller than n. */
    private static byte[] rfc6962(List<byte[]> leaves) {
        if (leaves.size() == 1) {
            return leaves.getFirst();
        }
        int k = Integer.highestOneBit(leaves.size() - 1);
        return MerkleTree.nodeHash(rfc6962(leaves.subList(0, k)), rfc6962(leaves.subList(k, leaves.size())));
    }

    private static List<byte[]> leaves(int n) {
        List<byte[]> leaves = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            leaves.add(MerkleTree.leafHash(("leaf-" + i).getBytes(StandardCharsets.UTF_8)));
        }
        return leaves;
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] concat(byte[]... parts) {
        var out = new java.io.ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }
}
