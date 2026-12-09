package io.github.yitingzhiqi.trustscf.iot.api;

import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * Device signature scheme: Ed25519 (RFC 8032) over the exact MQTT payload bytes, Base64 encoded.
 * Keys travel as Base64 of their standard encodings (X.509 SubjectPublicKeyInfo for public keys,
 * PKCS#8 for private keys). JDK only, no provider needed (Ed25519 is built in since JDK 15).
 *
 * <p>Why Ed25519 and not HMAC: see docs/adr/0011-iot-ingest-mqtt-and-device-signatures.md.
 */
public final class DeviceSignatures {

    public static final String ALGORITHM = "Ed25519";

    private DeviceSignatures() {
    }

    public static KeyPair generateKeyPair() {
        try {
            return KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 not available in this JDK", e);
        }
    }

    public static String sign(PrivateKey key, byte[] payload) {
        try {
            var signer = Signature.getInstance(ALGORITHM);
            signer.initSign(key);
            signer.update(payload);
            return Base64.getEncoder().encodeToString(signer.sign());
        } catch (InvalidKeyException e) {
            throw new IllegalArgumentException("Not an Ed25519 private key", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 signing failed", e);
        }
    }

    /**
     * Returns true only when {@code signatureBase64} is a valid Ed25519 signature of
     * {@code payload} under {@code key}. Malformed input is a failed verification, never an
     * exception, so callers can count it as a rejection.
     */
    public static boolean verify(PublicKey key, byte[] payload, String signatureBase64) {
        if (key == null || payload == null || signatureBase64 == null) {
            return false;
        }
        try {
            var signature = Base64.getDecoder().decode(signatureBase64);
            var verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(key);
            verifier.update(payload);
            return verifier.verify(signature);
        } catch (IllegalArgumentException | SignatureException | InvalidKeyException e) {
            return false;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 verification unavailable", e);
        }
    }

    public static String encodePublicKey(PublicKey key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    public static String encodePrivateKey(PrivateKey key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    /** Parses a Base64 X.509 Ed25519 public key; throws {@link IllegalArgumentException} if invalid. */
    public static PublicKey decodePublicKey(String base64) {
        try {
            var key = KeyFactory.getInstance(ALGORITHM)
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64)));
            return key;
        } catch (IllegalArgumentException | InvalidKeySpecException | NullPointerException e) {
            throw new IllegalArgumentException("Not a Base64 X.509 Ed25519 public key", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 not available in this JDK", e);
        }
    }

    /** Parses a Base64 PKCS#8 Ed25519 private key; throws {@link IllegalArgumentException} if invalid. */
    public static PrivateKey decodePrivateKey(String base64) {
        try {
            return KeyFactory.getInstance(ALGORITHM)
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (IllegalArgumentException | InvalidKeySpecException | NullPointerException e) {
            throw new IllegalArgumentException("Not a Base64 PKCS#8 Ed25519 private key", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 not available in this JDK", e);
        }
    }
}
