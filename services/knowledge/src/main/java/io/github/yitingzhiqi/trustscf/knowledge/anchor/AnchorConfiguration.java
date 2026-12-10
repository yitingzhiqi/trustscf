package io.github.yitingzhiqi.trustscf.knowledge.anchor;

import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeProperties;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import java.net.http.HttpClient;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

@Configuration(proxyBeanMethods = false)
class AnchorConfiguration {

    @Bean
    @ConditionalOnMissingBean
    LedgerClient ledgerClient(KnowledgeProperties properties) {
        KnowledgeProperties.Ledger ledger = properties.ledger();
        if (ledger.baseUrl() == null || ledger.baseUrl().isBlank()) {
            throw new IllegalStateException("trustscf.knowledge.ledger.base-url (TRUSTSCF_KNOWLEDGE_LEDGER_BASE_URL)"
                    + " is required, e.g. http://ledger:8080");
        }
        if (ledger.readTimeout().compareTo(properties.anchoring().lease()) >= 0) {
            throw new IllegalStateException(
                    "trustscf.knowledge.ledger.read-timeout must be shorter than trustscf.knowledge.anchoring.lease");
        }
        var requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(ledger.connectTimeout()).build());
        requestFactory.setReadTimeout(ledger.readTimeout());
        RestClient client = RestClient.builder().baseUrl(ledger.baseUrl()).requestFactory(requestFactory).build();
        var api = HttpServiceProxyFactory.builderFor(RestClientAdapter.create(client)).build()
                .createClient(HttpLedgerClient.LedgerApi.class);
        return new HttpLedgerClient(api);
    }

    @Bean
    AnchorDispatcher anchorDispatcher(DocumentRepository versions, LedgerClient ledger,
            KnowledgeProperties properties, Clock clock) {
        KnowledgeProperties.Anchoring a = properties.anchoring();
        return new AnchorDispatcher(versions, ledger, a.initialBackoff(), a.maxBackoff(), a.lease(), clock);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "trustscf.knowledge.anchoring.enabled", havingValue = "true", matchIfMissing = true)
    static class SchedulingConfiguration {

        @Bean
        AnchorScheduler anchorScheduler(AnchorDispatcher dispatcher, KnowledgeProperties properties) {
            return new AnchorScheduler(dispatcher, properties.anchoring().batchSize());
        }
    }
}
