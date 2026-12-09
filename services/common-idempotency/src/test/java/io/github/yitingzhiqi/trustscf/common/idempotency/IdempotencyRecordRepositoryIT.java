package io.github.yitingzhiqi.trustscf.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

/** The durable guard: the unique index on MySQL 8.4, created by the shared Flyway script. */
@SpringBootTest(properties = {"spring.application.name=idem-it", "spring.flyway.locations=classpath:db/common"})
@Import(TestContainersConfig.class)
class IdempotencyRecordRepositoryIT {

    @Autowired
    IdempotencyRecordRepository records;

    @Autowired
    TransactionTemplate tx;

    @Test
    void secondClaimOfTheSameKeyIsRejected() {
        var key = UUID.randomUUID().toString();
        records.claim("test.op", key);

        assertThatThrownBy(() -> records.claim("test.op", key))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(CommonErrorCode.DUPLICATE_REQUEST));
    }

    @Test
    void sameKeyInAnotherScopeIsIndependent() {
        var key = UUID.randomUUID().toString();
        records.claim("test.op-a", key);
        records.claim("test.op-b", key);

        assertThat(records.exists("test.op-a", key)).isTrue();
        assertThat(records.exists("test.op-b", key)).isTrue();
    }

    @Test
    void keysAreCaseSensitive() {
        var key = "Key-" + UUID.randomUUID();
        records.claim("test.op", key);
        records.claim("test.op", key.toLowerCase(java.util.Locale.ROOT));

        assertThat(records.exists("test.op", key.toLowerCase(java.util.Locale.ROOT))).isTrue();
    }

    @Test
    void rolledBackBusinessTransactionReleasesTheClaim() {
        var key = UUID.randomUUID().toString();

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            records.claim("test.op", key);
            throw new IllegalStateException("business write failed");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(records.exists("test.op", key)).isFalse();
        records.claim("test.op", key);
    }
}
