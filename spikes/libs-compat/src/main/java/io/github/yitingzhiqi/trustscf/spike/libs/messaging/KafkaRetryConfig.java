package io.github.yitingzhiqi.trustscf.spike.libs.messaging;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Retry failed records in place for longer than the PROCESSING TTL, so an event that
 * is "in progress" elsewhere (or whose processor failed) is retried rather than dropped
 * after the default 10 quick attempts.
 */
@Configuration(proxyBeanMethods = false)
public class KafkaRetryConfig {

    @Bean
    DefaultErrorHandler kafkaErrorHandler() {
        var backOff = new ExponentialBackOff(200, 2.0);
        backOff.setMaxInterval(5_000);
        backOff.setMaxElapsedTime(ReceivableEventListener.PROCESSING_TTL.multipliedBy(4).toMillis());
        return new DefaultErrorHandler(backOff);
    }
}
