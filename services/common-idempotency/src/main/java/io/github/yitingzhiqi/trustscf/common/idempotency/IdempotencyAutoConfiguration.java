package io.github.yitingzhiqi.trustscf.common.idempotency;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Wires the idempotency guard on Redis, the unique-index repository when a DataSource exists,
 * ({@link IdempotencyWebAutoConfiguration} adds the HTTP interceptor). Keys are prefixed with
 * {@code trustscf.idempotency.key-prefix} (default {@code idem:<spring.application.name>:}) so
 * services and CI runs sharing one Redis never collide.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration"})
public class IdempotencyAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(StringRedisTemplate.class)
    IdempotencyStore redisIdempotencyStore(StringRedisTemplate redis) {
        return new RedisIdempotencyStore(redis);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(IdempotencyStore.class)
    IdempotencyGuard idempotencyGuard(IdempotencyStore store,
            @Value("${trustscf.idempotency.key-prefix:idem:${spring.application.name:app}:}") String keyPrefix) {
        return new IdempotencyGuard(store, keyPrefix);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(JdbcClient.class)
    IdempotencyRecordRepository idempotencyRecordRepository(JdbcClient jdbc) {
        return new IdempotencyRecordRepository(jdbc);
    }
}
