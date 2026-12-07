package io.github.yitingzhiqi.trustscf.spike.ledger.api;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * A 32-byte hash as stored on chain ({@code bytes32}). Business services compute SHA-256 over the
 * original document (kept in MinIO) or over a Merkle batch, and only this value goes on chain.
 * Immutable: the bytes are copied in and out.
 */
public final class Digest {

    public static final int LENGTH = 32;
    private static final HexFormat HEX = HexFormat.of();

    private final byte[] bytes;

    private Digest(byte[] bytes) {
        this.bytes = bytes;
    }

    public static Digest of(byte[] bytes) {
        Objects.requireNonNull(bytes, "digest bytes");
        if (bytes.length != LENGTH) {
            throw new IllegalArgumentException("Digest must be " + LENGTH + " bytes, got " + bytes.length);
        }
        if (isAllZero(bytes)) {
            throw new IllegalArgumentException("Digest must not be all zero (reserved for 'not anchored')");
        }
        return new Digest(bytes.clone());
    }

    public static Digest ofHex(String hex) {
        Objects.requireNonNull(hex, "digest hex");
        String clean = hex.startsWith("0x") || hex.startsWith("0X") ? hex.substring(2) : hex;
        return of(HEX.parseHex(clean));
    }

    /** SHA-256 of the given content. */
    public static Digest sha256(byte[] content) {
        try {
            return of(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is mandatory in every JDK", e);
        }
    }

    public byte[] toBytes() {
        return bytes.clone();
    }

    public String toHex() {
        return HEX.formatHex(bytes);
    }

    static boolean isAllZero(byte[] value) {
        for (byte b : value) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Digest other && MessageDigest.isEqual(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return "0x" + toHex();
    }
}
