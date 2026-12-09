package io.github.yitingzhiqi.trustscf.ledger.chain;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The service ships the ABI and bytecode reviewed in T006. The copy must not drift from the
 * reviewed build (see contracts/ledger/README.md "Compile").
 */
class TrustLedgerArtifactsTest {

    private static final Path REVIEWED = Path.of("../../spikes/ledger-fisco/src/main/resources/contracts");

    @Test
    void abiAndBytecodeMatchTheReviewedBuild() throws IOException {
        assertThat(TrustLedgerArtifacts.abi()).isEqualTo(Files.readString(REVIEWED.resolve("TrustLedger.abi")).strip());
        assertThat(TrustLedgerArtifacts.bin()).isEqualTo(Files.readString(REVIEWED.resolve("TrustLedger.bin")).strip());
    }

    @Test
    void abiHasEveryFunctionTheAdapterCalls() {
        assertThat(TrustLedgerArtifacts.abi())
                .contains("\"anchorHash\"", "\"getAnchor\"", "\"recordStateChange\"", "\"getHistory\"");
    }
}
