package io.github.yitingzhiqi.trustscf.mcp;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Settings under {@code trustscf.mcp}: where the services are. */
@ConfigurationProperties("trustscf.mcp")
public record McpProperties(@DefaultValue Service scfCore, @DefaultValue Service iotIngest,
        @DefaultValue Service reconcile, @DefaultValue Service ledger, @DefaultValue Service knowledge) {

    /**
     * @param baseUrl        e.g. {@code http://scf-core:8080}; required
     * @param connectTimeout TCP connect timeout of one call
     * @param readTimeout    response timeout of one call
     */
    public record Service(String baseUrl, @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("5s") Duration readTimeout) {
    }
}
