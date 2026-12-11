package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.scf.ScfCoreApi;
import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/** How scf-core answers become what the model sees. */
class ScfCoreToolsTest {

    private FakeHttp scf;
    private ScfCoreTools tools;

    @BeforeEach
    void setUp() {
        scf = new FakeHttp();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newHttpClient());
        factory.setReadTimeout(Duration.ofSeconds(2));
        RestClient client = RestClient.builder().baseUrl(scf.url("")).requestFactory(factory).build();
        tools = new ScfCoreTools(HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client)).build()
                .createClient(ScfCoreApi.class));
    }

    @AfterEach
    void tearDown() {
        scf.close();
    }

    @Test
    void readsTheReceivable() {
        scf.then(Reply.ok(FakeHttp.RECEIVABLE_42));

        ScfCoreApi.ReceivableView view = tools.getReceivable(" 42 ");

        assertThat(view.receivableNo()).isEqualTo("AR-2026-0042");
        assertThat(view.status()).isEqualTo("CONFIRMED");
        assertThat(view.debtorId()).isEqualTo("BUYER:001");
        assertThat(scf.requests().getFirst().path()).isEqualTo("/api/scf/receivables/42");
    }

    @Test
    void malformedIdNeverReachesScfCore() {
        for (String bad : new String[] {"", "abc", "-1", "0", "1/../../orders", "12345678901234567890"}) {
            assertThatThrownBy(() -> tools.getReceivable(bad)).isInstanceOf(AgentToolException.class)
                    .hasMessage("receivableId must be a decimal number string");
        }
        assertThatThrownBy(() -> tools.getReceivable(null)).isInstanceOf(AgentToolException.class);
        assertThat(scf.requests()).isEmpty();
    }

    @Test
    void statusCodesBecomeShortMessages() {
        scf.then(new Reply(404, "{}")).then(new Reply(403, "{}")).then(new Reply(500, "{\"detail\":\"db down\"}"));

        assertThatThrownBy(() -> tools.getReceivable("1")).hasMessage("receivable 1 not found");
        assertThatThrownBy(() -> tools.getReceivable("2")).hasMessage("the risk agent may not read receivable 2");
        assertThatThrownBy(() -> tools.getReceivable("3"))
                .hasMessage("scf-core is temporarily unavailable; try later");
    }

    @Test
    void unreachableScfCoreIsTemporary() {
        scf.close();
        assertThatThrownBy(() -> tools.getReceivable("1")).isInstanceOf(AgentToolException.class)
                .hasMessage("scf-core is temporarily unavailable; try later");
    }
}
