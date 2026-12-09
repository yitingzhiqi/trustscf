package io.github.yitingzhiqi.trustscf.devicesim;

import io.github.yitingzhiqi.trustscf.iot.api.DeviceSignatures;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Properties;

/**
 * Per-device private key and next sequence number, in a properties file, so a second run reuses
 * the registered keys and continues the sequence. Restarting at seq 1 would make iot-ingest drop
 * every reading as a duplicate. The file holds private keys of synthetic devices only; it is
 * written with owner-only permissions and must not be committed (see .gitignore).
 */
public final class DeviceStateStore {

    /** One device's identity. */
    public record DeviceKeys(PrivateKey privateKey, PublicKey publicKey) {
    }

    private final Path file;
    private final Properties properties = new Properties();

    public DeviceStateStore(Path file) throws IOException {
        this.file = file;
        if (Files.exists(file)) {
            try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(in);
            }
        }
    }

    /** Existing keys of the device, or a new key pair remembered for {@link #save}. */
    public DeviceKeys keysFor(String deviceId) {
        var privateKey = properties.getProperty(deviceId + ".private");
        var publicKey = properties.getProperty(deviceId + ".public");
        if (privateKey != null && publicKey != null) {
            return new DeviceKeys(DeviceSignatures.decodePrivateKey(privateKey), DeviceSignatures.decodePublicKey(publicKey));
        }
        KeyPair pair = DeviceSignatures.generateKeyPair();
        properties.setProperty(deviceId + ".private", DeviceSignatures.encodePrivateKey(pair.getPrivate()));
        properties.setProperty(deviceId + ".public", DeviceSignatures.encodePublicKey(pair.getPublic()));
        return new DeviceKeys(pair.getPrivate(), pair.getPublic());
    }

    /** Next sequence number to use; starts at 1. */
    public long nextSeq(String deviceId) {
        return Long.parseLong(properties.getProperty(deviceId + ".next-seq", "1"));
    }

    public void setNextSeq(String deviceId, long nextSeq) {
        properties.setProperty(deviceId + ".next-seq", Long.toString(nextSeq));
    }

    /** Atomically replaces the file (write to a temp file, then move). */
    public synchronized void save() throws IOException {
        var dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        var tmp = Files.createTempFile(dir, ".device-sim", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException e) {
                // Non-POSIX file system (Windows): rely on the user's profile directory ACLs.
            }
            try (Writer out = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                properties.store(out, "TrustSCF device-sim: synthetic device keys and sequence numbers. Do not commit.");
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
