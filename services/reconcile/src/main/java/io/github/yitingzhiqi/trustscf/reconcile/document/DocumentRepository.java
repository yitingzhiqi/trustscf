package io.github.yitingzhiqi.trustscf.reconcile.document;

import io.github.yitingzhiqi.trustscf.reconcile.api.DocumentType;
import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import io.github.yitingzhiqi.trustscf.reconcile.api.SourceParty;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/** SQL access to {@code recon_document}. Versions are unique by (batch, type, number, hash). */
@Repository
public class DocumentRepository {

    private static final String COLUMNS = """
            id, batch_no, doc_type, doc_no, source_party, order_no, invoice_no, quantity, amount, currency,
            issued_on, content_hash""";

    private static final RowMapper<StoredDocument> MAPPER = DocumentRepository::map;

    private final JdbcClient jdbc;

    public DocumentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a new version. Throws DuplicateKeyException when this exact version is already stored. */
    public long insert(ReconDocument d, String contentHash, Instant now) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO recon_document (batch_no, doc_type, doc_no, source_party, order_no, invoice_no, quantity,
                    amount, currency, issued_on, content_hash, created_at)
                VALUES (:batchNo, :docType, :docNo, :sourceParty, :orderNo, :invoiceNo, :quantity, :amount, :currency,
                    :issuedOn, :contentHash, :now)""")
                .param("batchNo", d.batchNo())
                .param("docType", d.docType().name())
                .param("docNo", d.docNo())
                .param("sourceParty", d.sourceParty().name())
                .param("orderNo", d.orderNo())
                .param("invoiceNo", d.invoiceNo())
                .param("quantity", d.quantity())
                .param("amount", d.amount())
                .param("currency", d.currency())
                .param("issuedOn", d.issuedOn() == null ? null : Date.valueOf(d.issuedOn()))
                .param("contentHash", contentHash)
                .param("now", Timestamp.from(now))
                .update(keys, "id");
        return keys.getKeyAs(Number.class).longValue();
    }

    public Optional<StoredDocument> findVersion(String batchNo, DocumentType type, String docNo, String contentHash) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM recon_document
                WHERE batch_no = :batchNo AND doc_type = :docType AND doc_no = :docNo AND content_hash = :hash""")
                .param("batchNo", batchNo)
                .param("docType", type.name())
                .param("docNo", docNo)
                .param("hash", contentHash)
                .query(MAPPER)
                .optional();
    }

    /** Every version of every document in the batch, in arrival order. */
    public List<StoredDocument> findByBatch(String batchNo) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM recon_document WHERE batch_no = :batchNo ORDER BY id")
                .param("batchNo", batchNo)
                .query(MAPPER)
                .list();
    }

    /** Every version of one document number, in arrival order. */
    public List<StoredDocument> findVersions(String batchNo, DocumentType type, String docNo) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM recon_document
                WHERE batch_no = :batchNo AND doc_type = :docType AND doc_no = :docNo ORDER BY id""")
                .param("batchNo", batchNo)
                .param("docType", type.name())
                .param("docNo", docNo)
                .query(MAPPER)
                .list();
    }

    public List<StoredDocument> findByIds(Collection<Long> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("SELECT " + COLUMNS + " FROM recon_document WHERE id IN (:ids) ORDER BY id")
                .param("ids", ids)
                .query(MAPPER)
                .list();
    }

    private static StoredDocument map(ResultSet rs, int row) throws SQLException {
        Date issuedOn = rs.getDate("issued_on");
        int quantity = rs.getInt("quantity");
        Integer boxedQuantity = rs.wasNull() ? null : quantity;
        var document = new ReconDocument(rs.getString("batch_no"), DocumentType.valueOf(rs.getString("doc_type")),
                rs.getString("doc_no"), SourceParty.valueOf(rs.getString("source_party")), rs.getString("order_no"),
                rs.getString("invoice_no"), boxedQuantity, rs.getBigDecimal("amount"), rs.getString("currency"),
                issuedOn == null ? null : issuedOn.toLocalDate());
        return new StoredDocument(rs.getLong("id"), document, rs.getString("content_hash"));
    }
}
