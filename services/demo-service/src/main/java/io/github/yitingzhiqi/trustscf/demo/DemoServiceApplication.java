package io.github.yitingzhiqi.trustscf.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Minimal service built only from the common modules. It is the template every P1 service
 * starts from (ADR-005) and the target of the cloud debugging recipe (docs/cloud-debugging.md).
 */
@SpringBootApplication
public class DemoServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(DemoServiceApplication.class, args);
    }
}
