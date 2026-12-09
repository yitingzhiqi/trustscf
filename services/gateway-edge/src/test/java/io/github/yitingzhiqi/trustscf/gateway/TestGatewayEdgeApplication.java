package io.github.yitingzhiqi.trustscf.gateway;

import org.springframework.boot.SpringApplication;

/**
 * Starts the gateway with a throwaway Redis: {@code make dev-run S=gateway-edge}. Export
 * {@code GATEWAY_JWT_SECRET} first and mint tokens with {@code scripts/dev-token.sh}; see
 * docs/cloud-debugging.md. Cloud sessions and CI only, never a laptop (AGENTS.md 5.1).
 */
public class TestGatewayEdgeApplication {

    public static void main(String[] args) {
        SpringApplication.from(GatewayEdgeApplication::main).with(TestContainersConfig.class).run(args);
    }
}
