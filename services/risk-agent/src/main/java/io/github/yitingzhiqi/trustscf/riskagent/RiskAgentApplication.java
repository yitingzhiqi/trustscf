package io.github.yitingzhiqi.trustscf.riskagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Financing risk agent (P3, T301): answers a funder's question about a receivable or financing by letting
 * the model call allow-listed, read-only tools. It holds no data of its own yet; audit records arrive in T304.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class RiskAgentApplication {

    public static void main(String[] args) {
        SpringApplication.run(RiskAgentApplication.class, args);
    }
}
