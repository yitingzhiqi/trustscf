package io.github.yitingzhiqi.trustscf.reconcile.run;

import io.github.yitingzhiqi.trustscf.reconcile.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.reconcile.document.StoredDocument;
import io.github.yitingzhiqi.trustscf.reconcile.matching.Discrepancy;
import io.github.yitingzhiqi.trustscf.reconcile.matching.DiscrepancyType;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/** SQL access to {@code recon_run}, {@code recon_discrepancy} and {@code recon_discrepancy_document}. */
@Repository
public class RunRepository {

    private record RunRow(long id, String batchNo, String inputFingerprint, int documentCount, Instant createdAt) {
    }

    private record FindingRow(long id, int seq, String type, String orderNo, String invoiceNo, Integer quantityDiff,
            BigDecimal amountDiff, String currency) {
    }

    private record Link(long discrepancyId, long documentId) {
    }

    private static final RowMapper<RunRow> RUN_ROW = (rs, row) -> new RunRow(rs.getLong("id"),
            rs.getString("batch_no"), rs.getString("input_fingerprint"), rs.getInt("document_count"),
            rs.getTimestamp("created_at").toInstant());

    private final JdbcClient jdbc;
    private final DocumentRepository documents;

    public RunRepository(JdbcClient jdbc, DocumentRepository documents) {
        this.jdbc = jdbc;
        this.documents = documents;
    }

    /**
     * Inserts the run and its findings. Call inside a transaction. Throws DuplicateKeyException when a
     * run for the same batch and fingerprint already exists.
     */
    public long insert(String batchNo, String fingerprint, int documentCount, List<Discrepancy> findings,
            Instant now) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO recon_run (batch_no, input_fingerprint, document_count, discrepancy_count, created_at)
                VALUES (:batchNo, :fingerprint, :documentCount, :count, :now)""")
                .param("batchNo", batchNo)
                .param("fingerprint", fingerprint)
                .param("documentCount", documentCount)
                .param("count", findings.size())
                .param("now", Timestamp.from(now))
                .update(keys, "id");
        long runId = keys.getKeyAs(Number.class).longValue();
        int seq = 0;
        for (Discrepancy d : findings) {
            var findingKey = new GeneratedKeyHolder();
            jdbc.sql("""
                    INSERT INTO recon_discrepancy (run_id, seq, type, order_no, invoice_no, quantity_diff, amount_diff,
                        currency)
                    VALUES (:runId, :seq, :type, :orderNo, :invoiceNo, :quantityDiff, :amountDiff, :currency)""")
                    .param("runId", runId)
                    .param("seq", ++seq)
                    .param("type", d.type().name())
                    .param("orderNo", d.orderNo())
                    .param("invoiceNo", d.invoiceNo())
                    .param("quantityDiff", d.quantityDiff())
                    .param("amountDiff", d.amountDiff())
                    .param("currency", d.currency())
                    .update(findingKey, "id");
            long findingId = findingKey.getKeyAs(Number.class).longValue();
            int position = 0;
            for (StoredDocument s : d.documents()) {
                jdbc.sql("""
                        INSERT INTO recon_discrepancy_document (discrepancy_id, position, document_id)
                        VALUES (:findingId, :position, :documentId)""")
                        .param("findingId", findingId)
                        .param("position", ++position)
                        .param("documentId", s.id())
                        .update();
            }
        }
        return runId;
    }

    public Optional<StoredRun> findByFingerprint(String batchNo, String fingerprint) {
        return jdbc.sql("""
                SELECT id, batch_no, input_fingerprint, document_count, created_at
                  FROM recon_run WHERE batch_no = :batchNo AND input_fingerprint = :fingerprint""")
                .param("batchNo", batchNo)
                .param("fingerprint", fingerprint)
                .query(RUN_ROW)
                .optional()
                .map(this::load);
    }

    public Optional<StoredRun> findById(long id) {
        return jdbc.sql("SELECT id, batch_no, input_fingerprint, document_count, created_at FROM recon_run WHERE id = :id")
                .param("id", id)
                .query(RUN_ROW)
                .optional()
                .map(this::load);
    }

    public Optional<StoredRun> findLatest(String batchNo) {
        return jdbc.sql("""
                SELECT id, batch_no, input_fingerprint, document_count, created_at
                  FROM recon_run WHERE batch_no = :batchNo ORDER BY id DESC LIMIT 1""")
                .param("batchNo", batchNo)
                .query(RUN_ROW)
                .optional()
                .map(this::load);
    }

    /** The documents of one finding, in their listed order; empty when the finding does not exist. */
    public List<StoredDocument> findingDocuments(long discrepancyId) {
        List<Long> ids = jdbc.sql("""
                SELECT document_id FROM recon_discrepancy_document
                 WHERE discrepancy_id = :id ORDER BY position""")
                .param("id", discrepancyId)
                .query(Long.class)
                .list();
        Map<Long, StoredDocument> byId = documents.findByIds(ids).stream()
                .collect(Collectors.toMap(StoredDocument::id, Function.identity()));
        return ids.stream().map(byId::get).toList();
    }

    private StoredRun load(RunRow run) {
        List<FindingRow> rows = jdbc.sql("""
                SELECT id, seq, type, order_no, invoice_no, quantity_diff, amount_diff, currency
                  FROM recon_discrepancy WHERE run_id = :runId ORDER BY seq""")
                .param("runId", run.id())
                .query(FindingRow.class)
                .list();
        List<Link> links = jdbc.sql("""
                SELECT l.discrepancy_id, l.document_id
                  FROM recon_discrepancy_document l JOIN recon_discrepancy d ON d.id = l.discrepancy_id
                 WHERE d.run_id = :runId ORDER BY l.discrepancy_id, l.position""")
                .param("runId", run.id())
                .query(Link.class)
                .list();
        Map<Long, StoredDocument> docs = documents.findByIds(links.stream().map(Link::documentId).distinct().toList())
                .stream().collect(Collectors.toMap(StoredDocument::id, Function.identity()));
        Map<Long, List<StoredDocument>> byFinding = new LinkedHashMap<>();
        for (Link link : links) {
            byFinding.computeIfAbsent(link.discrepancyId(), k -> new ArrayList<>()).add(docs.get(link.documentId()));
        }
        List<StoredRun.Finding> findings = rows.stream()
                .map(r -> new StoredRun.Finding(r.id(), r.seq(), new Discrepancy(DiscrepancyType.valueOf(r.type()),
                        r.orderNo(), r.invoiceNo(), byFinding.getOrDefault(r.id(), List.of()), r.quantityDiff(),
                        r.amountDiff(), r.currency())))
                .toList();
        return new StoredRun(run.id(), run.batchNo(), run.inputFingerprint(), run.documentCount(), run.createdAt(),
                findings);
    }
}
