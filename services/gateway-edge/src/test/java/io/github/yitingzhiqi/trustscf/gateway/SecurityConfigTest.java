package io.github.yitingzhiqi.trustscf.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Startup checks on the signing key: the gateway refuses to start with a missing or weak key. */
class SecurityConfigTest {

    private static GatewayEdgeProperties withSecret(String secret) {
        return new GatewayEdgeProperties(Map.of(),
                new GatewayEdgeProperties.Jwt(secret, "iss", "aud", Duration.ofSeconds(30)),
                new GatewayEdgeProperties.RateLimit(1, 1, "p"));
    }

    @Test
    void missingSecretFailsStartup() {
        assertThatThrownBy(() -> new SecurityConfig().jwtDecoder(withSecret(null)))
                .hasMessageContaining("GATEWAY_JWT_SECRET");
        assertThatThrownBy(() -> new SecurityConfig().jwtDecoder(withSecret(" ")))
                .hasMessageContaining("GATEWAY_JWT_SECRET");
    }

    @Test
    void shortOrMalformedSecretFailsStartup() {
        var short31 = Base64.getEncoder().encodeToString(new byte[31]);
        assertThatThrownBy(() -> new SecurityConfig().jwtDecoder(withSecret(short31)))
                .hasMessageContaining("256 bits");
        assertThatThrownBy(() -> new SecurityConfig().jwtDecoder(withSecret("not base64 !!")))
                .hasMessageContaining("Base64");
    }

    @Test
    void validSecretBuildsADecoderAndIsNeverPrinted() {
        var properties = withSecret(TestTokens.SECRET);
        assertThat(new SecurityConfig().jwtDecoder(properties)).isNotNull();
        assertThat(properties.toString()).doesNotContain(TestTokens.SECRET);
    }
}
