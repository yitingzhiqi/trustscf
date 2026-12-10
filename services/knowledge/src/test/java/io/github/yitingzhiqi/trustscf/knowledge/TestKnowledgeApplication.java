package io.github.yitingzhiqi.trustscf.knowledge;

import org.springframework.boot.SpringApplication;

/**
 * Starts knowledge with a throwaway MySQL and SeaweedFS: {@code make dev-run S=knowledge}. Cloud sessions and
 * CI only, never a laptop (AGENTS.md 5.1); see docs/cloud-debugging.md. Without
 * TRUSTSCF_KNOWLEDGE_LEDGER_BASE_URL an in-process {@link FakeLedger} stands in for the ledger service.
 */
public class TestKnowledgeApplication {

    public static void main(String[] args) {
        if (System.getenv("TRUSTSCF_KNOWLEDGE_LEDGER_BASE_URL") == null) {
            @SuppressWarnings("resource") // lives as long as the JVM
            FakeLedger ledger = new FakeLedger();
            System.setProperty("trustscf.knowledge.ledger.base-url", ledger.baseUrl());
            System.out.println("Fake ledger for anchoring and verification: " + ledger.baseUrl());
        }
        SpringApplication.from(KnowledgeApplication::main).with(TestContainersConfig.class).run(args);
    }
}
