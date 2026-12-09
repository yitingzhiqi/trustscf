package io.github.yitingzhiqi.trustscf.iot.ingest;

import org.springframework.boot.SpringApplication;

/**
 * Starts iot-ingest with throwaway EMQX, Kafka and Redis: {@code make dev-run S=iot-ingest}.
 * Cloud sessions and CI only, never a laptop (AGENTS.md 5.1); see docs/cloud-debugging.md.
 */
public class TestIotIngestApplication {

    public static void main(String[] args) {
        SpringApplication.from(IotIngestApplication::main).with(TestContainersConfig.class).run(args);
    }
}
