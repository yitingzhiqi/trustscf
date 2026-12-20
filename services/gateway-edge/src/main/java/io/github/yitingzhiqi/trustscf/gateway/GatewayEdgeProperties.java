package io.github.yitingzhiqi.trustscf.gateway;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of gateway-edge, bound from {@code trustscf.gateway.*}. Secrets and upstream addresses
 * come from the environment; nothing secret has a default.
 *
 * @param routes    public routes by id: which external path prefix goes to which upstream
 * @param jwt       how bearer tokens are verified
 * @param rateLimit per-caller token bucket kept in Redis
 */
@ConfigurationProperties("trustscf.gateway")
public record GatewayEdgeProperties(Map<String, Route> routes, Jwt jwt, RateLimit rateLimit) {

    public GatewayEdgeProperties {
        routes = routes == null ? Map.of() : Map.copyOf(routes);
    }

    /**
     * @param path Ant-style path pattern of the public API, e.g. {@code /api/scf/**}
     * @param uri  upstream base address, e.g. {@code http://scf-core:8080}
     * @param methods HTTP methods forwarded; empty means all. A request with another method finds no route
     *                (404), so a read-only route such as iot-ingest's batch windows (T602) cannot reach the
     *                service's write endpoints under the same prefix.
     */
    public record Route(String path, URI uri, List<HttpMethod> methods) {

        public Route {
            methods = methods == null ? List.of() : List.copyOf(methods);
        }
    }

    /**
     * @param secret    Base64 HMAC key, at least 256 bits; from {@code GATEWAY_JWT_SECRET}, never committed
     * @param issuer    required {@code iss} claim
     * @param audience  required value in the {@code aud} claim
     * @param clockSkew tolerated clock difference when checking {@code exp} and {@code nbf}
     */
    public record Jwt(String secret, @DefaultValue("trustscf-dev") String issuer,
            @DefaultValue("trustscf-api") String audience, @DefaultValue("30s") Duration clockSkew) {

        @Override
        public String toString() {
            // Keep the key out of anything that prints the configuration.
            return "Jwt[issuer=" + issuer + ", audience=" + audience + ", clockSkew=" + clockSkew + "]";
        }
    }

    /**
     * @param replenishRate  tokens added per second, i.e. the sustained requests per second per caller
     * @param burstCapacity  bucket size, i.e. the largest burst a caller may send at once
     * @param keyPrefix      prefix of the Redis keys, so environments sharing one Redis stay apart
     */
    public record RateLimit(@DefaultValue("20") int replenishRate, @DefaultValue("40") int burstCapacity,
            @DefaultValue("trustscf:gateway-edge") String keyPrefix) {
    }
}
