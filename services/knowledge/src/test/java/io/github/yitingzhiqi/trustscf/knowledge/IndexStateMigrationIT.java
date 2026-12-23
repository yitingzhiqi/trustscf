package io.github.yitingzhiqi.trustscf.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGeneration;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerationRepository;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexRepository;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexSpec;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexState;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexStatus;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * V3 on a database that already holds index states (T617): they become the states of generation 1, unchanged. V4 on
 * one that already holds a generation (T624): it was built with the only model there was, and lacks no vectors.
 */
class IndexStateMigrationIT {

    @Test
    void existingIndexStatesBecomeGenerationOne() {
        try (var mysql = new MySQLContainer(DockerImageName.parse("mysql:8.4.13"))) {
            mysql.start();
            var dataSource = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
            var jdbc = JdbcClient.create(dataSource);
            Flyway.configure().dataSource(dataSource).target("2").load().migrate();
            insert(jdbc, 1, "SUPERSEDED", null, 7);
            insert(jdbc, 2, "INDEXED", null, 9);
            insert(jdbc, 3, "FAILED", "CONTENT_MISMATCH", null);

            Flyway.configure().dataSource(dataSource).target("3").load().migrate();
            jdbc.sql("""
                    INSERT INTO kn_index_generation (id, status, rules_version, dimensions, max_chars, overlap_chars,
                        lead_chars, vector_collection, keyword_index, created_by, created_at)
                    VALUES (1, 'ACTIVE', 1, 1024, 500, 80, 200, 'c', 'i', 'system', NOW(6))""").update();
            Flyway.configure().dataSource(dataSource).load().migrate();

            IndexGeneration generation = new IndexGenerationRepository(jdbc).findActive().orElseThrow();
            assertThat(generation.spec()).isEqualTo(
                    new IndexSpec(1, 1024, 500, 80, 200, "qwen/text-embedding-v4", null));

            var index = new IndexRepository(jdbc);
            IndexState served = index.find(1, "contract-1", 2).orElseThrow();
            assertThat(served.status()).isEqualTo(IndexStatus.INDEXED);
            assertThat(served.chunks()).isEqualTo(9);
            assertThat(served.attempts()).isEqualTo(4);
            assertThat(served.missingVectors()).isNull();
            assertThat(index.find(1, "contract-1", 3).orElseThrow().error()).isEqualTo("CONTENT_MISMATCH");
            assertThat(index.indexedVersions(1, List.of("contract-1"))).isEqualTo(Map.of("contract-1", 2));
            // So the application knows that generation 1 predates it and that its rules are unknown.
            assertThat(index.hasIndexed(1)).isTrue();
            assertThat(index.countByStatus(2)).as("nothing is in a later generation yet")
                    .containsEntry(IndexStatus.PENDING, 3).containsEntry(IndexStatus.INDEXED, 0);
        }
    }

    private static void insert(JdbcClient jdbc, int version, String status, String error, Integer chunks) {
        jdbc.sql("""
                INSERT INTO kn_document_version (doc_id, version, doc_type, title, media_type, size_bytes, content_hash,
                    object_key, anchor_key, anchor_status, anchor_next_at, created_at, index_status, index_attempts,
                    index_error, index_chunks)
                VALUES ('contract-1', :version, 'CONTRACT', 't', 'text/markdown', 1, :version, 'k', :version,
                    'SUBMITTED', NOW(6), NOW(6), :status, 4, :error, :chunks)""")
                .param("version", version)
                .param("status", status)
                .param("error", error)
                .param("chunks", chunks)
                .update();
    }
}
