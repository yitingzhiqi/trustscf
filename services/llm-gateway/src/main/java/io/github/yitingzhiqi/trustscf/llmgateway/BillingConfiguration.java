package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "trustscf.llm-gateway.billing", name = "enabled", matchIfMissing = true)
@Import(DataSourceAutoConfiguration.class)
class BillingConfiguration {

    @Bean
    @DependsOn("dataSource") // Drain the writer before closing the connection pool.
    UsageWriter usageWriter(BillingSettings settings) {
        return new UsageWriter(settings.queueCapacity());
    }

    @Bean
    BillingUsage billingUsage(BillingSettings settings, UsageStore store, UsageWriter writer,
            @Qualifier("rateLimitClock") Clock clock) {
        return new BillingUsage(settings, store, writer, clock);
    }
}
