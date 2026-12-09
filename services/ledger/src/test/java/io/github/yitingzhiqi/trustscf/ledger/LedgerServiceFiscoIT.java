package io.github.yitingzhiqi.trustscf.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.chain.TrustLedgerArtifacts;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.fisco.bcos.sdk.v3.BcosSDK;
import org.fisco.bcos.sdk.v3.transaction.manager.transactionv1.AssembleTransactionService;
import org.fisco.bcos.sdk.v3.transaction.manager.transactionv1.utils.TransactionRequestBuilder;
import org.fisco.bcos.sdk.v3.transaction.model.dto.TransactionResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The service end to end on a real FISCO BCOS node: HTTP, message table on MySQL, SDK, contract.
 * Runs only where a chain is up (dev-aws, T102 acceptance), like {@code FiscoLedgerServiceIT}:
 * {@code FISCO_CONFIG} points to the SDK config.toml whose [account] owns the contract it deploys.
 */
@EnabledIfEnvironmentVariable(named = "FISCO_CONFIG", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.ledger.chain.mode=FISCO",
        "trustscf.ledger.dispatch.enabled=false"})
@Import(TestContainersConfig.class)
class LedgerServiceFiscoIT {

    @DynamicPropertySource
    static void freshContract(DynamicPropertyRegistry registry) throws Exception {
        String config = System.getenv("FISCO_CONFIG");
        String group = System.getenv().getOrDefault("FISCO_GROUP", "group0");
        BcosSDK sdk = BcosSDK.build(config);
        try {
            var deploy = new TransactionRequestBuilder(TrustLedgerArtifacts.abi(), null, null)
                    .setBin(TrustLedgerArtifacts.bin())
                    .buildDeployRequest(List.of());
            TransactionResponse response = new AssembleTransactionService(sdk.getClient(group)).deployContract(deploy);
            assertThat(response.getTransactionReceipt().getStatus()).as(response.getReturnMessage()).isZero();
            String address = response.getContractAddress();
            registry.add("trustscf.ledger.chain.fisco.config-file", () -> config);
            registry.add("trustscf.ledger.chain.fisco.group", () -> group);
            registry.add("trustscf.ledger.chain.fisco.contract-address", () -> address);
        } finally {
            sdk.stopAll();
        }
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder post(String path, String json) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
    }

    @Test
    void anchorStateChangesAndHistoryOnTheRealChain() throws Exception {
        String key = "FISCO-IT-" + UUID.randomUUID().toString().substring(0, 8);
        String hash = Digest.sha256("cold-chain batch".getBytes(StandardCharsets.UTF_8)).toHex();

        var anchored = send(post("/api/ledger/anchors", "{\"businessKey\":\"" + key + "\",\"hash\":\"" + hash + "\"}"));
        var again = send(post("/api/ledger/anchors", "{\"businessKey\":\"" + key + "\",\"hash\":\"" + hash + "\"}"));
        var created = send(post("/api/ledger/state-changes",
                "{\"businessKey\":\"" + key + "\",\"requestId\":\"r1\",\"from\":\"NONE\",\"to\":\"CREATED\"}"));
        var stale = send(post("/api/ledger/state-changes",
                "{\"businessKey\":\"" + key + "\",\"requestId\":\"r2\",\"from\":\"CONFIRMED\",\"to\":\"SETTLED\"}"));

        assertThat(anchored.statusCode()).as(anchored.body()).isEqualTo(200);
        assertThat(anchored.body()).contains("\"status\":\"SUCCEEDED\"", "\"applied\":true");
        assertThat(again.body()).contains("\"duplicate\":true");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(stale.body()).contains("LEDGER.STATE_MISMATCH");
        assertThat(send(get("/api/ledger/anchors/" + key + "/verification?hash=" + hash)).body())
                .contains("\"status\":\"MATCH\"");
        assertThat(send(get("/api/ledger/history/" + key)).body())
                .contains("\"kind\":\"ANCHOR\"", "\"kind\":\"STATE_CHANGE\"", "\"to\":\"CREATED\"");
    }
}
