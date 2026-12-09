package io.github.yitingzhiqi.trustscf.reconcile.arbitration;

import io.github.yitingzhiqi.trustscf.reconcile.ReconcileProperties;
import java.net.http.HttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

@Configuration(proxyBeanMethods = false)
class LedgerClientConfiguration {

    @Bean
    @ConditionalOnMissingBean
    LedgerVerifier ledgerVerifier(ReconcileProperties properties) {
        ReconcileProperties.Ledger ledger = properties.ledger();
        if (ledger.baseUrl() == null || ledger.baseUrl().isBlank()) {
            throw new IllegalStateException("trustscf.reconcile.ledger.base-url (TRUSTSCF_RECONCILE_LEDGER_BASE_URL) is"
                    + " required, e.g. http://ledger:8080");
        }
        var requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(ledger.connectTimeout()).build());
        requestFactory.setReadTimeout(ledger.readTimeout());
        RestClient client = RestClient.builder().baseUrl(ledger.baseUrl()).requestFactory(requestFactory).build();
        var api = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client)).build()
                .createClient(HttpLedgerVerifier.LedgerApi.class);
        return new HttpLedgerVerifier(api);
    }
}
