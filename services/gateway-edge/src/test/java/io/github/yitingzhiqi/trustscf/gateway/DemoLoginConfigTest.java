package io.github.yitingzhiqi.trustscf.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatNoException;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/** Startup checks of the demo login (T601): it refuses personas the gateway would reject itself. */
class DemoLoginConfigTest {

    private static DemoLoginProperties demo(Duration ttl, Map<String, DemoLoginProperties.Persona> personas) {
        return new DemoLoginProperties(true, ttl, personas);
    }

    private static Map<String, DemoLoginProperties.Persona> buyer(String callerId, List<String> roles) {
        return Map.of("BUYER", new DemoLoginProperties.Persona(callerId, roles));
    }

    private static GatewayEdgeProperties gateway() {
        return new GatewayEdgeProperties(Map.of(),
                new GatewayEdgeProperties.Jwt(TestTokens.SECRET, "iss", "aud", Duration.ofSeconds(30)),
                new GatewayEdgeProperties.RateLimit(1, 1, "p"));
    }

    @Test
    void validPersonasPass() {
        assertThatNoException().isThrownBy(() -> DemoLoginConfig.validate(
                demo(Duration.ofMinutes(15), buyer("BUYER-0001", List.of("BUYER")))));
        assertThatNoException().isThrownBy(() -> DemoLoginConfig.validate(
                demo(Duration.ofMinutes(1), buyer("party:x.y_z-1", List.of()))));
    }

    @Test
    void ttlAboveFifteenMinutesOrNotPositiveFailsStartup() {
        for (var ttl : new Duration[] {Duration.ofMinutes(15).plusSeconds(1), Duration.ZERO, Duration.ofSeconds(-1)}) {
            assertThatThrownBy(() -> DemoLoginConfig.validate(demo(ttl, buyer("BUYER-0001", List.of("BUYER")))))
                    .hasMessageContaining("15 minutes");
        }
    }

    @Test
    void callerIdTheGatewayWouldRejectFailsStartup() {
        for (var callerId : new String[] {"BUYER 0001", "", "a".repeat(65), "x\ny"}) {
            assertThatThrownBy(() -> DemoLoginConfig.validate(demo(Duration.ofMinutes(5), buyer(callerId, List.of()))))
                    .hasMessageContaining("caller-id");
        }
        assertThatThrownBy(() -> DemoLoginConfig.validate(demo(Duration.ofMinutes(5), buyer(null, List.of()))))
                .hasMessageContaining("caller-id");
    }

    @Test
    void malformedRolesOrPersonaNamesFailStartup() {
        assertThatThrownBy(() -> DemoLoginConfig.validate(demo(Duration.ofMinutes(5),
                buyer("BUYER-0001", List.of("buyer"))))).hasMessageContaining("roles");
        assertThatThrownBy(() -> DemoLoginConfig.validate(demo(Duration.ofMinutes(5),
                buyer("BUYER-0001", Collections.nCopies(9, "BUYER"))))).hasMessageContaining("roles");
        assertThatThrownBy(() -> DemoLoginConfig.validate(demo(Duration.ofMinutes(5),
                Map.of("buyer", new DemoLoginProperties.Persona("BUYER-0001", List.of()))))).hasMessageContaining("name");
        assertThatThrownBy(() -> DemoLoginConfig.validate(demo(Duration.ofMinutes(5), Map.of())))
                .hasMessageContaining("empty");
    }

    @Test
    void enablingItLogsAWarningAndTheIssuerRejectsUnknownPersonas() {
        var logger = (Logger) LoggerFactory.getLogger(DemoLoginConfig.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var issuer = new DemoLoginConfig().demoTokenIssuer(gateway(),
                    demo(Duration.ofMinutes(15), buyer("BUYER-0001", List.of("BUYER"))));
            assertThat(appender.list).anySatisfy(e -> assertThat(e.getFormattedMessage())
                    .contains("demo login is enabled"));
            assertThat(issuer.issue("BUYER")).isNotNull();
            assertThat(issuer.issue("FUNDER")).isNull();
            assertThat(issuer.issue(null)).isNull();
        } finally {
            logger.detachAppender(appender);
        }
    }
}
