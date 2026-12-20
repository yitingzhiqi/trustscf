package io.github.yitingzhiqi.trustscf.gateway;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Demo login (T601, ADR-0010): one-click tokens for fixed demo personas, bound from
 * {@code trustscf.gateway.demo-login.*}. Off by default; only throwaway demo environments turn it on.
 *
 * @param enabled  whether {@code POST /auth/demo/token} exists at all
 * @param ttl      lifetime of a minted token, at most {@link #MAX_TTL}
 * @param personas persona name (what the browser sends) to the identity the token carries
 */
@ConfigurationProperties("trustscf.gateway.demo-login")
public record DemoLoginProperties(@DefaultValue("false") boolean enabled, @DefaultValue("15m") Duration ttl,
        Map<String, Persona> personas) {

    /** Property that switches the demo login on. */
    public static final String ENABLED = "trustscf.gateway.demo-login.enabled";

    /** Same ceiling as {@code dev-token.sh}'s default: a leaked demo token is useless soon. */
    public static final Duration MAX_TTL = Duration.ofMinutes(15);

    public DemoLoginProperties {
        personas = personas == null ? Map.of() : Map.copyOf(personas);
    }

    /**
     * @param callerId the token's {@code sub}: the party id used in the demo data
     * @param roles    the token's {@code roles} claim
     */
    public record Persona(String callerId, List<String> roles) {

        public Persona {
            roles = roles == null ? List.of() : List.copyOf(roles);
        }
    }
}
