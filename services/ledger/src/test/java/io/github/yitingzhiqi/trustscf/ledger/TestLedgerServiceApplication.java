package io.github.yitingzhiqi.trustscf.ledger;

import org.springframework.boot.SpringApplication;

/**
 * Starts the ledger with a throwaway MySQL and the in-memory chain: {@code make dev-run S=ledger}.
 * Cloud sessions and CI only, never a laptop (AGENTS.md 5.1); see docs/cloud-debugging.md.
 * The real chain is only reachable from dev-aws; there run with TRUSTSCF_LEDGER_CHAIN_MODE=FISCO.
 */
public class TestLedgerServiceApplication {

    public static void main(String[] args) {
        if (System.getenv("TRUSTSCF_LEDGER_CHAIN_MODE") == null) {
            System.setProperty("trustscf.ledger.chain.mode", "IN_MEMORY");
        }
        SpringApplication.from(LedgerServiceApplication::main).with(TestContainersConfig.class).run(args);
    }
}
