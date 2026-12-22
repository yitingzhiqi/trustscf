package io.github.yitingzhiqi.trustscf.llmgateway;

import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Import;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "trustscf.llm-gateway.billing", name = "enabled", matchIfMissing = true)
@Import(DataSourceAutoConfiguration.class)
class BillingConfiguration {

    @Bean
    UsageSpool usageSpool(BillingSettings settings) {
        return new UsageSpool(Path.of(settings.spool().directory()), settings.spool().maxSize().toBytes());
    }

    @Bean
    @DependsOn("dataSource") // Drain the writer before closing the connection pool.
    @DependsOnDatabaseInitialization // Rows spooled before a restart are written at once.
    UsageWriter usageWriter(BillingSettings settings, UsageStore store, UsageSpool spool, MeterRegistry meters) {
        return new UsageWriter(store, spool, settings.queueCapacity(), UsageWriter.Timing.DEFAULT, meters);
    }

    @Bean
    BillingUsage billingUsage(BillingSettings settings, UsageWriter writer,
            @Qualifier("rateLimitClock") Clock clock) {
        return new BillingUsage(settings, writer::write, clock);
    }
}
