package io.github.yitingzhiqi.trustscf.demo;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.idempotency.IdempotencyRecordRepository;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class DemoOrderService {

    static final String CREATE_SCOPE = "demo.order-create";

    private final JdbcClient jdbc;
    private final IdempotencyRecordRepository idempotencyRecords;

    DemoOrderService(JdbcClient jdbc, IdempotencyRecordRepository idempotencyRecords) {
        this.jdbc = jdbc;
        this.idempotencyRecords = idempotencyRecords;
    }

    /**
     * The durable half of the idempotency guard: the claim and the business row commit or roll
     * back together, so a duplicate that got past Redis still cannot create a second order.
     */
    @Transactional
    long create(String idempotencyKey, String sku, int quantity) {
        idempotencyRecords.claim(CREATE_SCOPE, idempotencyKey);
        var keys = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO demo_order (sku, quantity) VALUES (:sku, :quantity)")
                .param("sku", sku)
                .param("quantity", quantity)
                .update(keys);
        return keys.getKeyAs(Number.class).longValue();
    }

    DemoOrder find(long id) {
        return jdbc.sql("SELECT id, sku, quantity, created_at FROM demo_order WHERE id = :id")
                .param("id", id)
                .query((rs, n) -> new DemoOrder(rs.getLong("id"), rs.getString("sku"), rs.getInt("quantity"),
                        rs.getTimestamp("created_at").toInstant()))
                .optional()
                .orElseThrow(() -> new BusinessException(DemoErrorCode.ORDER_NOT_FOUND));
    }
}
