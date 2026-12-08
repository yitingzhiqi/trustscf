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
    void twoPhaseKeyIsDoneOnlyAfterComplete() {
        var key = UUID.randomUUID().toString();
        var first = guard.begin(key, Duration.ofSeconds(30));

        assertThat(first.claim()).isEqualTo(IdempotencyGuard.Claim.ACQUIRED);
        assertThat(guard.begin(key, Duration.ofSeconds(30)).claim())
                .as("while processing, others must wait, not skip").isEqualTo(IdempotencyGuard.Claim.IN_PROGRESS);
        assertThat(guard.complete(key, first.token(), Duration.ofMinutes(1))).isTrue();
        assertThat(guard.begin(key, Duration.ofSeconds(30)).claim()).isEqualTo(IdempotencyGuard.Claim.DONE);
    }

    @Test
    void abortedAttemptCanBeRetried() {
        var key = UUID.randomUUID().toString();
        var first = guard.begin(key, Duration.ofSeconds(30));

        assertThat(guard.abort(key, "PROCESSING:not-the-owner")).as("only the owner may abort").isFalse();
        assertThat(guard.abort(key, first.token())).isTrue();
        assertThat(guard.begin(key, Duration.ofSeconds(30)).claim()).isEqualTo(IdempotencyGuard.Claim.ACQUIRED);
    }

    @Test
    void crashedAttemptExpiresAndIsProcessedAgain() throws InterruptedException {
        var key = UUID.randomUUID().toString();
        var crashed = guard.begin(key, Duration.ofMillis(300));
        // No complete/abort: the process "died" mid-way.

        Thread.sleep(600);

        var retry = guard.begin(key, Duration.ofSeconds(30));
        assertThat(retry.claim()).isEqualTo(IdempotencyGuard.Claim.ACQUIRED);
        assertThat(guard.complete(key, crashed.token(), Duration.ofMinutes(1)))
                .as("a late finisher must not overwrite the new owner's key").isFalse();
        assertThat(guard.complete(key, retry.token(), Duration.ofMinutes(1))).isTrue();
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
