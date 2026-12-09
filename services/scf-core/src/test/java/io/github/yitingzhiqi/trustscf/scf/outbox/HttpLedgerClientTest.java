package io.github.yitingzhiqi.trustscf.scf.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.ReceivableState;
import io.github.yitingzhiqi.trustscf.ledger.api.RequestId;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import java.io.IOException;
import java.net.ServerSocket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

class HttpLedgerClientTest {

    private static final StateChangeRequest REQUEST = new StateChangeRequest(BusinessKey.of("RCV-1"),
            RequestId.of("scf-core-outbox-7"), ReceivableState.CREATED, ReceivableState.CONFIRMED);
    private static final String ANCHOR_HASH = "ab".repeat(32);
    private static final AnchorRequest ANCHOR = new AnchorRequest(BusinessKey.of("FIN-1:DISBURSED"),
            Digest.ofHex(ANCHOR_HASH));

    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://ledger.test");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final HttpLedgerClient client = new HttpLedgerClient(HttpServiceProxyFactory
            .builderFor(RestClientAdapter.create(builder.build())).build()
            .createClient(HttpLedgerClient.LedgerApi.class));

    @ParameterizedTest
    @ValueSource(ints = {200, 202})
    void acceptedReturnsTheLedgerMessageId(int status) {
        server.expect(requestTo("http://ledger.test/api/ledger/state-changes"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"businessKey":"RCV-1","requestId":"scf-core-outbox-7","from":"CREATED","to":"CONFIRMED"}"""))
                .andRespond(withStatus(HttpStatus.valueOf(status)).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"messageId\":42,\"status\":\"PENDING\",\"duplicate\":false}"));

        assertThat(client.submitStateChange(REQUEST)).isEqualTo(42L);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 202})
    void anchorPostsTheKeyAndHashAndReturnsTheLedgerMessageId(int status) {
        server.expect(requestTo("http://ledger.test/api/ledger/anchors"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"businessKey":"FIN-1:DISBURSED","hash":"%s"}""".formatted(ANCHOR_HASH),
                        JsonCompareMode.STRICT))
                .andRespond(withStatus(HttpStatus.valueOf(status)).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"messageId\":43,\"status\":\"PENDING\",\"duplicate\":true}"));

        assertThat(client.submitAnchor(ANCHOR)).isEqualTo(43L);
        server.verify();
    }

    @Test
    void anchorHashConflictIsFinalAndCarriesTheLedgerCode() {
        server.expect(requestTo("http://ledger.test/api/ledger/anchors"))
                .andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body("{\"status\":409,\"code\":\"LEDGER.HASH_CONFLICT\"}"));

        assertThatThrownBy(() -> client.submitAnchor(ANCHOR))
                .isInstanceOf(LedgerRejectedException.class)
                .extracting(e -> ((LedgerRejectedException) e).errorCode()).isEqualTo("LEDGER.HASH_CONFLICT");
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 409, 422})
    void businessErrorsAreFinalAndCarryTheLedgerCode(int status) {
        server.expect(requestTo("http://ledger.test/api/ledger/state-changes"))
                .andRespond(withStatus(HttpStatus.valueOf(status)).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                        .body("{\"status\":" + status + ",\"code\":\"LEDGER.REQUEST_ID_CONFLICT\"}"));

        assertThatThrownBy(() -> client.submitStateChange(REQUEST))
                .isInstanceOf(LedgerRejectedException.class)
                .satisfies(e -> assertThat(((LedgerRejectedException) e).errorCode())
                        .isEqualTo("LEDGER.REQUEST_ID_CONFLICT"));
    }

    @Test
    void businessErrorWithoutAReadableBodyStillHasACode() {
        server.expect(requestTo("http://ledger.test/api/ledger/state-changes"))
                .andRespond(withStatus(HttpStatus.CONFLICT).body("not json"));

        assertThatThrownBy(() -> client.submitStateChange(REQUEST))
                .isInstanceOf(LedgerRejectedException.class)
                .satisfies(e -> assertThat(((LedgerRejectedException) e).errorCode()).isEqualTo("HTTP_409"));
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 404, 429, 500, 503})
    void everythingElseIsTemporary(int status) {
        server.expect(requestTo("http://ledger.test/api/ledger/state-changes"))
                .andRespond(withStatus(HttpStatus.valueOf(status)));

        assertThatThrownBy(() -> client.submitStateChange(REQUEST))
                .isInstanceOf(LedgerUnavailableException.class);
    }

    @Test
    void connectionRefusedIsTemporary() throws IOException {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        var refused = new HttpLedgerClient(HttpServiceProxyFactory
                .builderFor(RestClientAdapter.create(RestClient.builder().baseUrl("http://127.0.0.1:" + port).build()))
                .build().createClient(HttpLedgerClient.LedgerApi.class));

        assertThatThrownBy(() -> refused.submitStateChange(REQUEST)).isInstanceOf(LedgerUnavailableException.class);
    }
}
