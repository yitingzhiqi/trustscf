package io.github.yitingzhiqi.trustscf.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** Single public entry point of TrustSCF: authenticates, rate-limits and routes API calls (ADR-010). */
@SpringBootApplication
@ConfigurationPropertiesScan
public class GatewayEdgeApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayEdgeApplication.class, args);
    }
}
