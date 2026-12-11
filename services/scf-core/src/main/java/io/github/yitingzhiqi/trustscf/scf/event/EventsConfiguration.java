package io.github.yitingzhiqi.trustscf.scf.event;

import io.github.yitingzhiqi.trustscf.scf.ScfProperties;
import io.github.yitingzhiqi.trustscf.scf.events.ScfTopics;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxBackoff;
import java.time.Clock;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
class EventsConfiguration {

    @Bean
    @ConditionalOnMissingBean
    EventPublisher eventPublisher(KafkaTemplate<String, String> template, ScfProperties properties) {
        return new KafkaEventPublisher(template, properties.events().sendTimeout());
    }

    @Bean
    EventDispatcher eventDispatcher(EventOutboxRepository outbox, EventPublisher publisher, ScfProperties properties,
            Clock clock) {
        ScfProperties.Events e = properties.events();
        return new EventDispatcher(outbox, publisher, new OutboxBackoff(e.initialBackoff(), e.maxBackoff()), e.lease(),
                clock);
    }

    /**
     * Publishing is on unless {@code trustscf.scf.events.enabled=false} (tests that drive the dispatcher by
     * hand). Rows are written either way; they wait in the table until a dispatcher runs.
     */
    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "trustscf.scf.events.enabled", havingValue = "true", matchIfMissing = true)
    static class PublishingConfiguration {

        @Bean
        EventScheduler eventScheduler(EventDispatcher dispatcher, ScfProperties properties) {
            return new EventScheduler(dispatcher, properties.events().batchSize());
        }

        /**
         * Creates both topics at startup when they are missing and the broker is reachable, with the broker's
         * default partition count. No count is declared on purpose: for an existing topic with fewer
         * partitions KafkaAdmin would add partitions, which moves keys to other partitions (one order's events
         * could then be read out of order) and stays unnoticed by consumers until their next metadata refresh.
         * Partition counts are an operator's decision, made once when the topic is created.
         */
        @Bean
        KafkaAdmin.NewTopics scfTopics(ScfProperties properties) {
            String env = properties.events().env();
            return new KafkaAdmin.NewTopics(
                    topic(ScfTopics.forEnv(env, ScfTopics.ORDER_EVENTS)),
                    topic(ScfTopics.forEnv(env, ScfTopics.RECEIVABLE_STATE_CHANGED)));
        }

        private static NewTopic topic(String name) {
            return TopicBuilder.name(name).build();
        }
    }
}
