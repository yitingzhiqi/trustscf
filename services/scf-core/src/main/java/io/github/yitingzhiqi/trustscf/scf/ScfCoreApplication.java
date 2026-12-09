package io.github.yitingzhiqi.trustscf.scf;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * scf-core: orders, goods receipts, receivables and financing.
 * Receivable state changes reach the ledger through a local outbox (ADR-0006).
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@MapperScan(basePackages = "io.github.yitingzhiqi.trustscf.scf", annotationClass = org.apache.ibatis.annotations.Mapper.class)
public class ScfCoreApplication {

    public static void main(String[] args) {
        SpringApplication.run(ScfCoreApplication.class, args);
    }
}
