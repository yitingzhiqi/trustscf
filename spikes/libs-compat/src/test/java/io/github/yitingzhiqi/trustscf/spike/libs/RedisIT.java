package io.github.yitingzhiqi.trustscf.spike.libs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.spike.libs.idempotency.IdempotencyGuard;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

@SpringBootTest
@Import(TestContainersConfig.class)
class RedisIT {

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    RedisConnectionFactory connectionFactory;

    @Autowired
    IdempotencyGuard guard;

    @Test
    void usesLettuceAndRoundTripsValues() {
        var key = "spike:" + UUID.randomUUID();
        redis.opsForValue().set(key, "冷链水果");

        assertThat(connectionFactory).isInstanceOf(LettuceConnectionFactory.class);
        assertThat(redis.opsForValue().get(key)).isEqualTo("冷链水果");
    }

    @Test
    void idempotencyKeyAcceptsOnlyTheFirstCaller() {
        var key = UUID.randomUUID().toString();

        assertThat(guard.firstTime(key, Duration.ofMinutes(1))).isTrue();
        assertThat(guard.firstTime(key, Duration.ofMinutes(1))).isFalse();
    }

    @Test
    void idempotencyKeyExpiresAfterTtl() throws InterruptedException {
        var key = UUID.randomUUID().toString();
        assertThat(guard.firstTime(key, Duration.ofMillis(300))).isTrue();

        Thread.sleep(600);

        assertThat(guard.firstTime(key, Duration.ofMillis(300))).isTrue();
    }

    @Test
    void lockCanOnlyBeReleasedByItsOwner() {
        var name = "receivable:" + UUID.randomUUID();
        var token = guard.tryLock(name, Duration.ofSeconds(10));

        assertThat(token).isNotNull();
        assertThat(guard.tryLock(name, Duration.ofSeconds(10))).as("second acquirer must fail").isNull();
        assertThat(guard.unlock(name, "not-the-owner")).isFalse();
        assertThat(guard.unlock(name, token)).isTrue();
        assertThat(guard.tryLock(name, Duration.ofSeconds(10))).as("free again after release").isNotNull();
    }
}
