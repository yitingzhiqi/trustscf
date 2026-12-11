package io.github.yitingzhiqi.trustscf.scf;

import org.springframework.boot.SpringApplication;

/**
 * Starts scf-core with a throwaway MySQL and Kafka: {@code make dev-run S=scf-core}. Cloud sessions and CI only,
 * never a laptop (AGENTS.md 5.1); see docs/cloud-debugging.md. Without TRUSTSCF_SCF_LEDGER_BASE_URL an
 * in-process {@link FakeLedger} stands in for the ledger service.
 */
public class TestScfCoreApplication {

    public static void main(String[] args) {
        if (System.getenv("TRUSTSCF_SCF_LEDGER_BASE_URL") == null) {
            @SuppressWarnings("resource") // lives as long as the JVM
            FakeLedger ledger = new FakeLedger();
            System.setProperty("trustscf.scf.ledger.base-url", ledger.baseUrl());
        }
        SpringApplication.from(ScfCoreApplication::main).with(TestContainersConfig.class, KafkaContainerConfig.class).run(args);
    }
}
