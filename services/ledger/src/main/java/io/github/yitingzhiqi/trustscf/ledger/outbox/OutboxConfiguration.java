package io.github.yitingzhiqi.trustscf.ledger.outbox;

import io.github.yitingzhiqi.trustscf.ledger.LedgerProperties;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerService;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
class OutboxConfiguration {

    @Bean
    @ConditionalOnMissingBean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    LedgerMessageDispatcher ledgerMessageDispatcher(LedgerMessageRepository messages, LedgerService ledger,
            LedgerProperties properties, Clock clock) {
        LedgerProperties.Dispatch d = properties.dispatch();
        return new LedgerMessageDispatcher(messages, ledger,
                new RetryPolicy(d.maxAttempts(), d.initialBackoff(), d.maxBackoff()), d.lease(), clock);
    }

    @Bean
    LedgerCommandService ledgerCommandService(LedgerMessageRepository messages, LedgerMessageDispatcher dispatcher,
            TransactionTemplate transactions, LedgerProperties properties, Clock clock) {
        return new LedgerCommandService(messages, dispatcher, transactions, clock,
                properties.dispatch().dispatchOnAccept());
    }

    @Bean
    LedgerMessageOperations ledgerMessageOperations(LedgerMessageRepository messages, MessageOperationLog log,
            LedgerMessageDispatcher dispatcher, TransactionTemplate transactions, LedgerProperties properties,
            Clock clock) {
        return new LedgerMessageOperations(messages, log, dispatcher, transactions, clock,
                properties.dispatch().dispatchOnAccept());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "trustscf.ledger.dispatch.enabled", havingValue = "true", matchIfMissing = true)
    static class SchedulingConfiguration {

        @Bean
        DispatchScheduler dispatchScheduler(LedgerMessageDispatcher dispatcher, LedgerProperties properties) {
            return new DispatchScheduler(dispatcher, properties.dispatch().batchSize());
        }
    }
}
