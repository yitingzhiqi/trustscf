package io.github.yitingzhiqi.trustscf.reconcile;

import org.springframework.boot.SpringApplication;

/**
 * Starts reconcile with a throwaway MySQL and Kafka: {@code make dev-run S=reconcile}. Cloud sessions and CI only,
 * never a laptop (AGENTS.md 5.1); see docs/cloud-debugging.md. Without TRUSTSCF_RECONCILE_LEDGER_BASE_URL
 * an in-process {@link FakeLedger} stands in for the ledger service; its base URL is logged so the data
 * generator can anchor into it.
 */
public class TestReconcileApplication {

    public static void main(String[] args) {
        if (System.getenv("TRUSTSCF_RECONCILE_LEDGER_BASE_URL") == null) {
            @SuppressWarnings("resource") // lives as long as the JVM
            FakeLedger ledger = new FakeLedger();
            System.setProperty("trustscf.reconcile.ledger.base-url", ledger.baseUrl());
            System.out.println("Fake ledger for anchoring and verification: " + ledger.baseUrl());
        }
        SpringApplication.from(ReconcileApplication::main)
                .with(TestContainersConfig.class, KafkaContainerConfig.class).run(args);
    }
}
