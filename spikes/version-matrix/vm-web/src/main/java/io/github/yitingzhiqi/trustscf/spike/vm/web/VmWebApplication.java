package io.github.yitingzhiqi.trustscf.spike.vm.web;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Minimal Spring Boot 4 application used to prove the JDK 25 baseline. */
@SpringBootApplication
public class VmWebApplication {

    public static void main(String[] args) {
        SpringApplication.run(VmWebApplication.class, args);
    }
}
