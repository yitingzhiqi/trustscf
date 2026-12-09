package io.github.yitingzhiqi.trustscf.scf.financing;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import io.github.yitingzhiqi.trustscf.scf.financing.Financing.Status;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class FinancingRepository {

    private static final String APPLICATION_KEY = "uk_financing_application";

    private final JdbcClient jdbc;

    FinancingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Reserves credit and locks the parent for subsequent writes in this transaction. */
    boolean reserve(long receivableId, BigDecimal amount) {
        return jdbc.sql("""
                UPDATE receivable
                   SET financing_committed = financing_committed + :amount
                 WHERE id = :id AND financing_remaining >= :amount
                   AND status IN ('CONFIRMED', 'FINANCING_REQUESTED', 'FINANCED')""")
                .param("id", receivableId)
                .param("amount", amount)
                .update() == 1;
    }

    /** Locks the same parent as reserve, serializing all changes to its financings. */
    boolean lockReceivable(long receivableId) {
        return jdbc.sql("SELECT id FROM receivable WHERE id = :id FOR UPDATE")
                .param("id", receivableId)
                .query(Long.class)
                .optional()
                .isPresent();
    }

    void release(long receivableId, BigDecimal amount) {
        jdbc.sql("UPDATE receivable SET financing_committed = financing_committed - :amount WHERE id = :id")
                .param("id", receivableId)
                .param("amount", amount)
                .update();
    }

    /** A current read for requests that could not reserve credit and will not try the insert. */
    boolean applicationExistsAfterFailedReservation(long receivableId, String applicationRef) {
        return jdbc.sql("""
                SELECT id FROM financing WHERE receivable_id = :receivableId AND application_ref = :ref FOR SHARE""")
                .param("receivableId", receivableId)
                .param("ref", applicationRef)
                .query(Long.class)
                .optional()
                .isPresent();
    }

    boolean hasOpenFinancings(long receivableId) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM financing
                     WHERE receivable_id = :receivableId AND status NOT IN ('SETTLED', 'REJECTED')
                )""")
                .param("receivableId", receivableId)
                .query(Boolean.class)
                .single();
    }

    void insert(long id, long receivableId, String applicationRef, BigDecimal amount, Instant now) {
        try {
            jdbc.sql("""
                    INSERT INTO financing (id, receivable_id, application_ref, amount, status, created_at, updated_at)
                    VALUES (:id, :receivableId, :ref, :amount, 'REQUESTED', :now, :now)""")
                    .param("id", id)
                    .param("receivableId", receivableId)
                    .param("ref", applicationRef)
                    .param("amount", amount)
                    .param("now", Timestamp.from(now))
                    .update();
        } catch (DuplicateKeyException e) {
            // MySQL ends duplicate-key errors with the quoted index name, optionally qualified.
            String detail = e.getMostSpecificCause().getMessage();
            if (detail != null && (detail.endsWith("'" + APPLICATION_KEY + "'")
                    || detail.endsWith("." + APPLICATION_KEY + "'"))) {
                throw new BusinessException(ScfErrorCode.DUPLICATE_FINANCING_APPLICATION);
            }
            throw e;
        }
    }

    Optional<Financing> find(long receivableId, long id) {
        return jdbc.sql("""
                SELECT id, receivable_id, application_ref, amount, status, current_confirmation_id, created_at, updated_at
                  FROM financing WHERE id = :id AND receivable_id = :receivableId""")
                .param("id", id)
                .param("receivableId", receivableId)
                .query((rs, row) -> new Financing(rs.getLong("id"), rs.getLong("receivable_id"),
                        rs.getString("application_ref"), rs.getBigDecimal("amount"),
                        Status.valueOf(rs.getString("status")), rs.getObject("current_confirmation_id", Long.class),
                        rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant()))
                .optional();
    }

    void changeStatus(long id, Status status, Instant now) {
        jdbc.sql("UPDATE financing SET status = :status, updated_at = :now WHERE id = :id")
                .param("id", id)
                .param("status", status.name())
                .param("now", Timestamp.from(now))
                .update();
    }

    void prepare(DisbursementConfirmation confirmation, Instant now) {
        jdbc.sql("""
                INSERT INTO disbursement_confirmation (id, financing_id, expires_at)
                VALUES (:id, :financingId, :expiresAt)""")
                .param("id", confirmation.id())
                .param("financingId", confirmation.financingId())
                .param("expiresAt", Timestamp.from(confirmation.expiresAt()))
                .update();
        jdbc.sql("""
                UPDATE financing
                   SET status = 'PENDING_CONFIRMATION', current_confirmation_id = :confirmationId, updated_at = :now
                 WHERE id = :id""")
                .param("confirmationId", confirmation.id())
                .param("id", confirmation.financingId())
                .param("now", Timestamp.from(now))
                .update();
    }

    Optional<DisbursementConfirmation> findConfirmation(long financingId, long id) {
        return jdbc.sql("""
                SELECT id, financing_id, expires_at FROM disbursement_confirmation
                 WHERE id = :id AND financing_id = :financingId""")
                .param("id", id)
                .param("financingId", financingId)
                .query((rs, row) -> new DisbursementConfirmation(rs.getLong("id"), rs.getLong("financing_id"),
                        rs.getTimestamp("expires_at").toInstant()))
                .optional();
    }
}
