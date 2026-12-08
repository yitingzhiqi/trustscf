package io.github.yitingzhiqi.trustscf.spike.libs;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** T004 spike application: wires MyBatis-Plus, Flyway, Redis and Kafka together. */
@SpringBootApplication
@MapperScan("io.github.yitingzhiqi.trustscf.spike.libs.receivable")
public class LibsCompatApplication {

    public static void main(String[] args) {
        SpringApplication.run(LibsCompatApplication.class, args);
    }
}
