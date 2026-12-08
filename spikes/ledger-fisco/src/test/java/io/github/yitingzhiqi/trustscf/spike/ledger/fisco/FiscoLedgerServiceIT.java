package io.github.yitingzhiqi.trustscf.spike.ledger.fisco;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.spike.ledger.LedgerServiceContract;
import io.github.yitingzhiqi.trustscf.spike.ledger.api.LedgerService;
import java.util.List;
import org.fisco.bcos.sdk.v3.BcosSDK;
import org.fisco.bcos.sdk.v3.client.Client;
import org.fisco.bcos.sdk.v3.transaction.manager.transactionv1.AssembleTransactionService;
import org.fisco.bcos.sdk.v3.transaction.manager.transactionv1.utils.TransactionRequestBuilder;
import org.fisco.bcos.sdk.v3.transaction.model.dto.TransactionResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * The shared {@link LedgerServiceContract} against a real FISCO BCOS 3.x node. Runs only in the
 * remote environment where a chain is up (T006 acceptance: "Java SDK writes and verifies a hash").
 *
 * <p>Environment:
 * <ul>
 *   <li>{@code FISCO_CONFIG}: path to the SDK {@code config.toml} (node certs next to it, never committed)</li>
 *   <li>{@code FISCO_GROUP}: group id, default {@code group0}</li>
 * </ul>
 * A fresh contract is deployed per run, so test data never mixes with earlier runs.
 */
@EnabledIfEnvironmentVariable(named = "FISCO_CONFIG", matches = ".+")
class FiscoLedgerServiceIT extends LedgerServiceContract {

    private static BcosSDK sdk;
    private static Client client;
    private static String contractAddress;

    @BeforeAll
    static void deployContract() throws Exception {
        sdk = BcosSDK.build(System.getenv("FISCO_CONFIG"));
        String group = System.getenv().getOrDefault("FISCO_GROUP", "group0");
        client = sdk.getClient(group);
        client.getCryptoSuite().generateRandomKeyPair();

        var deploy = new TransactionRequestBuilder(TrustLedgerArtifacts.abi(), null, null)
                .setBin(TrustLedgerArtifacts.bin())
                .buildDeployRequest(List.of());
        TransactionResponse response = new AssembleTransactionService(client).deployContract(deploy);
        assertThat(response.getTransactionReceipt().getStatus()).as(response.getReturnMessage()).isZero();
        contractAddress = response.getContractAddress();
    }

    @AfterAll
    static void stop() {
        if (sdk != null) {
            sdk.stopAll();
        }
    }

    @Override
    protected LedgerService createLedger() {
        return new FiscoLedgerService(new FiscoContractGateway(client, TrustLedgerArtifacts.abi(), contractAddress));
    }
}
