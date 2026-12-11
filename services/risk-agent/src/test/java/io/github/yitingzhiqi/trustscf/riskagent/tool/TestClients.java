package io.github.yitingzhiqi.trustscf.riskagent.tool;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

/** Clients pointed at a {@link FakeHttp}, built the way the service builds them. */
final class TestClients {

    private TestClients() {
    }

    static RestClient rest(FakeHttp server) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newHttpClient());
        factory.setReadTimeout(Duration.ofSeconds(2));
        return RestClient.builder().baseUrl(server.url("")).requestFactory(factory).build();
    }

    static <T> T proxy(Class<T> api, FakeHttp server) {
        return HttpServiceProxyFactory.builderFor(RestClientAdapter.create(rest(server))).build().createClient(api);
    }
}
