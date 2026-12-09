package io.github.yitingzhiqi.trustscf.ledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * The ledger service (T102): LedgerService (ADR-0002) behind an HTTP API. Writes go through the
 * local message table first and reach the chain asynchronously, so a chain outage never fails the
 * caller's request.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class LedgerServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(LedgerServiceApplication.class, args);
    }
}
