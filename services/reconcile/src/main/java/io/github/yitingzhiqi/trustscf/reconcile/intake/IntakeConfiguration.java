package io.github.yitingzhiqi.trustscf.reconcile.intake;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

@Configuration(proxyBeanMethods = false)
class IntakeConfiguration {

    /**
     * Boot wires this into the listener container. A temporary failure (the database is down) is retried
     * with backoff, forever: skipping would lose a document, and the partition simply waits. A message that
     * can never succeed (not JSON, or an event that breaks the document rules) is logged and skipped, so one
     * bad record cannot block every order behind it.
     */
    @Bean
    DefaultErrorHandler scfEventErrorHandler() {
        var backOff = new ExponentialBackOff(1_000, 2.0);
        backOff.setMaxInterval(60_000);
        var handler = new DefaultErrorHandler(backOff);
        handler.addNotRetryableExceptions(JacksonException.class, IllegalArgumentException.class,
                NullPointerException.class);
        return handler;
    }
}
