package io.github.yitingzhiqi.trustscf.iot.ingest;

import io.github.yitingzhiqi.trustscf.common.idempotency.IdempotencyGuard;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
class IotIngestConfiguration {

    @Bean
    @ConditionalOnMissingBean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    DeviceKeyRegistry deviceKeyRegistry(StringRedisTemplate redis, IotIngestProperties properties) {
        return new RedisDeviceKeyRegistry(redis, properties.env());
    }

    /** Created on startup if missing (KafkaAdmin). Replication 1: dev-aws runs a single broker. */
    @Bean
    NewTopic telemetryTopic(IotIngestProperties properties) {
        return TopicBuilder.name(properties.kafkaTopic()).partitions(properties.kafkaPartitions()).replicas(1).build();
    }

    @Bean
    TelemetryPublisher telemetryPublisher(KafkaTemplate<String, String> kafka, JsonMapper json,
            IotIngestProperties properties) {
        return new KafkaTelemetryPublisher(kafka, json, properties.kafkaTopic(), properties.kafkaSendTimeout());
    }

    @Bean
    TelemetryProcessor telemetryProcessor(IotIngestProperties properties, DeviceKeyRegistry keys,
            IdempotencyGuard guard, TelemetryPublisher publisher, JsonMapper json, Clock clock, MeterRegistry meters) {
        return new TelemetryProcessor(properties, keys, guard, publisher, json, clock, meters);
    }

    @Bean
    @ConditionalOnProperty(name = "trustscf.iot.mqtt.enabled", matchIfMissing = true)
    MqttTelemetrySubscriber mqttTelemetrySubscriber(IotIngestProperties properties, TelemetryProcessor processor,
            MeterRegistry meters) {
        return new MqttTelemetrySubscriber(properties, processor, meters);
    }
}
