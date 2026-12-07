package io.github.yitingzhiqi.trustscf.spike.ledger.fisco;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * ABI and bytecode of {@code contracts/ledger/TrustLedger.sol}, compiled with solc 0.8.11
 * (see {@code contracts/ledger/README.md}). Kept as classpath resources so the adapter and the
 * integration test use exactly the reviewed build output.
 */
public final class TrustLedgerArtifacts {

    private static final String BASE = "/contracts/TrustLedger.";

    private TrustLedgerArtifacts() {
    }

    public static String abi() {
        return read(BASE + "abi");
    }

    public static String bin() {
        return read(BASE + "bin");
    }

    private static String read(String path) {
        try (InputStream in = TrustLedgerArtifacts.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing classpath resource " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
