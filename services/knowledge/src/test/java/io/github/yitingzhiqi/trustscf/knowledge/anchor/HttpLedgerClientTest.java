package io.github.yitingzhiqi.trustscf.knowledge.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.knowledge.FakeLedger;
import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/** The HTTP mapping against an in-process stand-in of the ledger (no container). */
class HttpLedgerClientTest {

    private static final BusinessKey KEY = BusinessKey.of("DOC:contract-1:v1");
    private static final Digest HASH = Digest.sha256("v1".getBytes(StandardCharsets.UTF_8));
    private static final Digest OTHER = Digest.sha256("v2".getBytes(StandardCharsets.UTF_8));

    private final FakeLedger ledger = new FakeLedger();

    private HttpLedgerClient client(String baseUrl) {
        var api = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(RestClient.create(baseUrl))).build()
                .createClient(HttpLedgerClient.LedgerApi.class);
        return new HttpLedgerClient(api);
    }

    @AfterEach
    void stop() {
        ledger.close();
    }

    @Test
    void anchorsAndVerifies() {
        var client = client(ledger.baseUrl());
        assertThat(client.submitAnchor(new AnchorRequest(KEY, HASH))).isPositive();
        assertThat(ledger.anchored(KEY.value())).isEqualTo(HASH.toHex());

        assertThat(client.verify(KEY, HASH).status()).isEqualTo(VerifyResult.Status.MATCH);
        VerifyResult mismatch = client.verify(KEY, OTHER);
        assertThat(mismatch.status()).isEqualTo(VerifyResult.Status.MISMATCH);
        assertThat(mismatch.onChain()).contains(HASH);
        assertThat(client.verify(BusinessKey.of("DOC:none:v1"), HASH).status())
                .isEqualTo(VerifyResult.Status.NOT_ANCHORED);
    }

    @Test
    void anotherHashUnderTheKeyIsAFinalRefusalWithTheLedgersCode() {
        ledger.anchor(KEY.value(), OTHER.toHex());
        assertThatThrownBy(() -> client(ledger.baseUrl()).submitAnchor(new AnchorRequest(KEY, HASH)))
                .isInstanceOfSatisfying(LedgerRejectedException.class,
                        e -> assertThat(e.errorCode()).isEqualTo("LEDGER.HASH_CONFLICT"));
    }

    @Test
    void anOutageOrAWrongUrlIsTemporary() {
        ledger.setDown(true);
        var client = client(ledger.baseUrl());
        assertThatThrownBy(() -> client.submitAnchor(new AnchorRequest(KEY, HASH)))
                .isInstanceOf(LedgerUnavailableException.class);
        assertThatThrownBy(() -> client.verify(KEY, HASH)).isInstanceOf(LedgerUnavailableException.class);

        ledger.setDown(false);
        var wrongPath = client(ledger.baseUrl() + "/nowhere");
        assertThatThrownBy(() -> wrongPath.submitAnchor(new AnchorRequest(KEY, HASH)))
                .isInstanceOf(LedgerUnavailableException.class);
        assertThatThrownBy(() -> client("http://127.0.0.1:1").submitAnchor(new AnchorRequest(KEY, HASH)))
                .isInstanceOf(LedgerUnavailableException.class);
    }
}
