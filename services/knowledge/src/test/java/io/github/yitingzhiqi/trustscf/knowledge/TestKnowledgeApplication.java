package io.github.yitingzhiqi.trustscf.knowledge;

import org.springframework.boot.SpringApplication;

/**
 * Starts knowledge with a throwaway MySQL, SeaweedFS, Milvus and Elasticsearch: {@code make dev-run S=knowledge}.
 * Cloud sessions and CI only, never a laptop (AGENTS.md 5.1); see docs/cloud-debugging.md. Without
 * TRUSTSCF_KNOWLEDGE_LEDGER_BASE_URL an in-process {@link FakeLedger} stands in for the ledger service; without
 * TRUSTSCF_DASHSCOPE_API_KEY the {@link FakeModelClient} stands in for the embedding model.
 */
public class TestKnowledgeApplication {

    public static void main(String[] args) {
        if (System.getenv("TRUSTSCF_KNOWLEDGE_LEDGER_BASE_URL") == null) {
            @SuppressWarnings("resource") // lives as long as the JVM
            FakeLedger ledger = new FakeLedger();
            System.setProperty("trustscf.knowledge.ledger.base-url", ledger.baseUrl());
            System.out.println("Fake ledger for anchoring and verification: " + ledger.baseUrl());
        }
        if (System.getenv("TRUSTSCF_DASHSCOPE_API_KEY") == null) {
            System.out.println("No TRUSTSCF_DASHSCOPE_API_KEY: indexing uses the fake embedding model");
            SpringApplication.from(KnowledgeApplication::main).with(TestContainersConfig.class, FakeModelConfig.class)
                    .run(args);
        } else {
            SpringApplication.from(KnowledgeApplication::main).with(TestContainersConfig.class).run(args);
        }
    }
}
