package io.github.yitingzhiqi.trustscf.spike.ledger.fisco;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import org.fisco.bcos.sdk.jni.common.JniLibLoader;
import org.fisco.bcos.sdk.jni.utilities.keypair.KeyPairJniObj;
import org.fisco.bcos.sdk.v3.codec.ContractCodec;
import org.fisco.bcos.sdk.v3.crypto.CryptoSuite;
import org.fisco.bcos.sdk.v3.crypto.keypair.CryptoKeyPair;
import org.fisco.bcos.sdk.v3.model.CryptoType;
import org.junit.jupiter.api.Test;

/**
 * The parts of the FISCO BCOS Java SDK that work without a chain, on the JDK running the build
 * (JDK 25 per ADR-001). This is the offline half of the T006 compatibility question; the online
 * half is {@code FiscoLedgerServiceIT}.
 */
class FiscoSdkJdkCompatTest {

    @Test
    void runsOnTheProjectJdk() {
        assertThat(Runtime.version().feature()).isEqualTo(25);
    }

    @Test
    void pureJavaCryptoSignsAndVerifiesWithEcdsaAndSm() {
        for (int type : new int[] {CryptoType.ECDSA_TYPE, CryptoType.SM_TYPE}) {
            CryptoSuite suite = new CryptoSuite(type);
            CryptoKeyPair keyPair = suite.generateRandomKeyPair();
            String message = suite.hash("0x" + "ab".repeat(32));
            var signature = suite.sign(message, keyPair);

            assertThat(suite.verify(keyPair.getHexPublicKey(), message, signature.convertToString()))
                    .as("crypto type %d", type)
                    .isTrue();
            assertThat(keyPair.getAddress()).startsWith("0x").hasSize(42);
        }
    }

    @Test
    void encodesTrustLedgerCallsFromTheCommittedAbi() throws Exception {
        CryptoSuite suite = new CryptoSuite(CryptoType.ECDSA_TYPE);
        ContractCodec codec = new ContractCodec(suite.getHashImpl(), false);
        byte[] hash = new byte[32];
        hash[31] = 1;

        byte[] encoded = codec.encodeMethod(TrustLedgerArtifacts.abi(), "anchorHash", List.of("RCV-1", hash));

        // selector = first 4 bytes of keccak256("anchorHash(string,bytes32)")
        byte[] signatureHash = suite.hash("anchorHash(string,bytes32)".getBytes(StandardCharsets.UTF_8));
        String selector = HexFormat.of().formatHex(signatureHash, 0, 4);
        assertThat(HexFormat.of().formatHex(encoded, 0, 4)).isEqualTo(selector);
        // selector + string offset + bytes32 + string length + one padded word
        assertThat(encoded).hasSize(4 + 32 * 4);
        assertThat(encoded[4 + 32 + 31]).isEqualTo((byte) 1);
    }

    @Test
    void nativeJniLibraryLoadsAndCreatesAKeyPair() throws Exception {
        assumeTrue("linux".equals(JniLibLoader.getOs()) && "x86_64".equals(System.getProperty("os.arch").replace("amd64", "x86_64")),
                "bcos-sdk-jni ships linux x86_64, aarch64, macOS and Windows binaries; this check runs on linux x86_64");

        JniLibLoader.loadJniLibrary();
        long handle = KeyPairJniObj.createJniKeyPair(CryptoType.ECDSA_TYPE);
        try {
            assertThat(handle).isNotZero();
            assertThat(KeyPairJniObj.getJniKeyPairAddress(handle)).hasSizeGreaterThanOrEqualTo(40);
        } finally {
            KeyPairJniObj.destroyJniKeyPair(handle);
        }
    }
}
