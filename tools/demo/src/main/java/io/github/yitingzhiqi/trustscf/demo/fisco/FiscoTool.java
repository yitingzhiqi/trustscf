package io.github.yitingzhiqi.trustscf.demo.fisco;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.List;
import org.fisco.bcos.sdk.v3.BcosSDK;
import org.fisco.bcos.sdk.v3.client.Client;
import org.fisco.bcos.sdk.v3.crypto.CryptoSuite;
import org.fisco.bcos.sdk.v3.model.CryptoType;
import org.fisco.bcos.sdk.v3.transaction.manager.transactionv1.AssembleTransactionService;
import org.fisco.bcos.sdk.v3.transaction.manager.transactionv1.utils.TransactionRequestBuilder;

public final class FiscoTool {

    private FiscoTool() {
    }

    public static void main(String[] args) {
        try {
            if (args.length == 2 && "fisco-keygen".equals(args[0])) {
                System.out.println(keygen(Path.of(args[1])));
                return;
            }
            if (args.length == 3 && ("fisco-deploy".equals(args[0]) || "fisco-height".equals(args[0]))) {
                String result = query(args[0], args[1]);
                Files.writeString(Path.of(args[2]), result + "\n", StandardOpenOption.CREATE_NEW);
                if ("fisco-deploy".equals(args[0])) {
                    System.out.println(result);
                }
                return;
            }
            throw new IllegalArgumentException("Invalid FISCO tool command");
        } catch (Exception e) {
            // SDK errors can contain configuration or credential material.
            System.err.println("FISCO tool failed (" + e.getClass().getSimpleName() + ")");
            System.exit(1);
        }
    }

    private static String keygen(Path path) throws IOException {
        var crypto = new CryptoSuite(CryptoType.ECDSA_TYPE);
        try {
            var key = crypto.getCryptoKeyPair();
            var pem = Base64.getMimeEncoder(64, new byte[] {'\n'})
                    .encodeToString(key.getKeyPair().getPrivate().getEncoded());
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(path, "-----BEGIN PRIVATE KEY-----\n" + pem + "\n-----END PRIVATE KEY-----\n");
            return key.getAddress();
        } finally {
            crypto.destroy();
        }
    }

    private static String query(String command, String config) throws Exception {
        BcosSDK sdk = BcosSDK.build(config);
        try {
            Client client = sdk.getClient("group0");
            if ("fisco-height".equals(command)) {
                return client.getBlockNumber().getBlockNumber().toString();
            }
            var request = new TransactionRequestBuilder(artifact("abi"), null, null)
                    .setBin(artifact("bin")).buildDeployRequest(List.of());
            var response = new AssembleTransactionService(client).deployContract(request);
            if (response.getTransactionReceipt().getStatus() != 0
                    || !response.getContractAddress().matches("0x[0-9a-fA-F]{40}")) {
                throw new IllegalStateException("TrustLedger deployment failed");
            }
            return response.getContractAddress();
        } finally {
            sdk.stopAll();
        }
    }

    private static String artifact(String extension) throws IOException {
        try (InputStream input = FiscoTool.class.getResourceAsStream("/contracts/TrustLedger." + extension)) {
            if (input == null) {
                throw new IOException("Missing TrustLedger artifact");
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
    }
}
