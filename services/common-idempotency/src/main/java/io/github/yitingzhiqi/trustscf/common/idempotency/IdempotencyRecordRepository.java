package io.github.yitingzhiqi.trustscf.common.idempotency;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Durable idempotency guard: one row per (scope, key) in {@code idempotency_record}, protected
 * by a unique index. Call {@link #claim} inside the same database transaction as the business
 * write; a duplicate then rolls the whole transaction back, even when Redis forgot the key.
 *
 * <p>The table comes from {@code classpath:db/common/V0_1__create_idempotency_record.sql};
 * add {@code classpath:db/common} to {@code spring.flyway.locations}.
 */
public class IdempotencyRecordRepository {

    private final JdbcClient jdbc;

    public IdempotencyRecordRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the record, or throws {@link CommonErrorCode#DUPLICATE_REQUEST} if it exists.
     * Must run in the caller's transaction.
     */
    public void claim(String scope, String key) {
        try {
            jdbc.sql("INSERT INTO idempotency_record (scope, idem_key) VALUES (:scope, :key)")
                    .param("scope", scope)
                    .param("key", key)
                    .update();
        } catch (DuplicateKeyException e) {
            throw new BusinessException(CommonErrorCode.DUPLICATE_REQUEST);
        }
    }

    public boolean exists(String scope, String key) {
        return jdbc.sql("SELECT COUNT(*) FROM idempotency_record WHERE scope = :scope AND idem_key = :key")
                .param("scope", scope)
                .param("key", key)
                .query(Long.class)
                .single() > 0;
    }
}
