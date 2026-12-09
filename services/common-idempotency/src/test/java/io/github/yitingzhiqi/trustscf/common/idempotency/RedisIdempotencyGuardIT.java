package io.github.yitingzhiqi.trustscf.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

/** The same contract as the unit test, against a real Redis, through the auto-configuration. */
@SpringBootTest(properties = {"spring.application.name=idem-it", "spring.flyway.locations=classpath:db/common"})
@Import(TestContainersConfig.class)
class RedisIdempotencyGuardIT extends IdempotencyGuardContract {

    @Autowired
    IdempotencyGuard guard;

    @Autowired
    IdempotencyStore store;

    @Autowired
    StringRedisTemplate redis;

    @Override
    IdempotencyGuard guard() {
        return guard;
    }

    @Override
    void elapse(Duration duration) throws InterruptedException {
        Thread.sleep(duration.toMillis());
    }

    @Test
    void autoConfigurationUsesRedisWithAServicePrefix() {
        var attempt = guard.begin("prefix-check", LONG_TTL);

        assertThat(store).isInstanceOf(RedisIdempotencyStore.class);
        assertThat(redis.opsForValue().get("idem:idem-it:prefix-check")).isEqualTo(attempt.token());
        assertThat(redis.getExpire("idem:idem-it:prefix-check")).isPositive();
    }
}
