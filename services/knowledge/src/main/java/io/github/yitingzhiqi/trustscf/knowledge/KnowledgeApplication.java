package io.github.yitingzhiqi.trustscf.knowledge;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * knowledge: document import for the RAG question answering of P2. T203 stores each version's original in
 * S3 and anchors its SHA-256 through the ledger (ADR-0015); chunking, indexing and answering follow in
 * T204-T206.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class KnowledgeApplication {

    public static void main(String[] args) {
        SpringApplication.run(KnowledgeApplication.class, args);
    }
}
