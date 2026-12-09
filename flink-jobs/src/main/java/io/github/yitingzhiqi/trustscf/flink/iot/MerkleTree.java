package io.github.yitingzhiqi.trustscf.flink.iot;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/**
 * Binary SHA-256 Merkle tree with the domain separation of RFC 6962 (Certificate Transparency):
 * <ul>
 *   <li>leaf hash = SHA-256(0x00 || data)</li>
 *   <li>node hash = SHA-256(0x01 || left || right)</li>
 *   <li>odd level: the last node has no partner and moves up unchanged (it is <b>not</b> duplicated)</li>
 * </ul>
 * Built level by level this gives the same root as RFC 6962's recursive Merkle Tree Hash. The prefixes stop
 * a leaf from being passed off as an inner node, and promoting instead of duplicating avoids the
 * ambiguity where [a, b, c] and [a, b, c, c] share a root (CVE-2012-2459). Fixed by ADR-0012; changing
 * anything here invalidates every root already on chain.
 */
public final class MerkleTree {

    static final byte LEAF_PREFIX = 0x00;
    static final byte NODE_PREFIX = 0x01;

    private MerkleTree() {
    }

    public static byte[] leafHash(byte[] data) {
        MessageDigest sha = sha256();
        sha.update(LEAF_PREFIX);
        sha.update(data);
        return sha.digest();
    }

    public static byte[] nodeHash(byte[] left, byte[] right) {
        MessageDigest sha = sha256();
        sha.update(NODE_PREFIX);
        sha.update(left);
        sha.update(right);
        return sha.digest();
    }

    /**
     * @param leafHashes leaf hashes in leaf order (see {@link BatchAssembler} for the order of a batch)
     * @throws IllegalArgumentException when there are no leaves: an empty batch is never anchored
     */
    public static byte[] root(List<byte[]> leafHashes) {
        if (leafHashes.isEmpty()) {
            throw new IllegalArgumentException("A Merkle tree needs at least one leaf");
        }
        List<byte[]> level = new ArrayList<>(leafHashes);
        while (level.size() > 1) {
            List<byte[]> next = new ArrayList<>((level.size() + 1) / 2);
            for (int i = 0; i < level.size(); i += 2) {
                next.add(i + 1 < level.size() ? nodeHash(level.get(i), level.get(i + 1)) : level.get(i));
            }
            level = next;
        }
        return level.getFirst().clone();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is mandatory in every JDK", e);
        }
    }
}
