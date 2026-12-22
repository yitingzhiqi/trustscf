package io.github.yitingzhiqi.trustscf.scf.outbox;

import io.github.yitingzhiqi.trustscf.scf.ScfProperties;
import java.net.http.HttpClient;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;

@Configuration(proxyBeanMethods = false)
class OutboxConfiguration {

    @Bean
    @ConditionalOnMissingBean
    LedgerClient ledgerClient(ScfProperties properties) {
        ScfProperties.Ledger ledger = properties.ledger();
        if (ledger.baseUrl() == null || ledger.baseUrl().isBlank()) {
            throw new IllegalStateException(
                    "trustscf.scf.ledger.base-url (TRUSTSCF_SCF_LEDGER_BASE_URL) is required, e.g. http://ledger:8080");
        }
        if (ledger.readTimeout().compareTo(properties.outbox().lease()) >= 0) {
            throw new IllegalStateException("trustscf.scf.ledger.read-timeout must be shorter than the outbox lease");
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
    OutboxDispatcher outboxDispatcher(LedgerOutboxRepository outbox, LedgerClient ledger, ScfProperties properties,
            Clock clock) {
        ScfProperties.Outbox o = properties.outbox();
        return new OutboxDispatcher(outbox, ledger, new OutboxBackoff(o.initialBackoff(), o.maxBackoff()), o.lease(),
                clock);
    }

    @Bean
    OutboxOperations outboxOperations(LedgerOutboxRepository outbox, OutboxOperationLog log,
            TransactionTemplate transactions, Clock clock) {
        return new OutboxOperations(outbox, log, transactions, clock);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "trustscf.scf.outbox.enabled", havingValue = "true", matchIfMissing = true)
    static class SchedulingConfiguration {

        @Bean
        OutboxScheduler outboxScheduler(OutboxDispatcher dispatcher, ScfProperties properties) {
            return new OutboxScheduler(dispatcher, properties.outbox().batchSize());
        }
    }
}
