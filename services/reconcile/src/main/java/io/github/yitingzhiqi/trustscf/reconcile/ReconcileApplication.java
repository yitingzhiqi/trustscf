package io.github.yitingzhiqi.trustscf.reconcile;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * reconcile: four-way matching of orders, goods receipts, invoices and payments per batch, and
 * arbitration of disputed documents against their on-chain hashes (T107, ADR-0013).
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class ReconcileApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReconcileApplication.class, args);
    }
}
