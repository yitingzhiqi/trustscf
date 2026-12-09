package io.github.yitingzhiqi.trustscf.demo;

import org.springframework.boot.SpringApplication;

/**
 * Starts the service with throwaway dependencies: {@code make dev-run S=demo-service} (which runs
 * {@code spring-boot:test-run}). The containers stop when the service stops. Cloud sessions and
 * CI only, never a laptop (AGENTS.md 5.1); see docs/cloud-debugging.md.
 */
public class TestDemoServiceApplication {

    public static void main(String[] args) {
        SpringApplication.from(DemoServiceApplication::main).with(TestContainersConfig.class).run(args);
    }
}
