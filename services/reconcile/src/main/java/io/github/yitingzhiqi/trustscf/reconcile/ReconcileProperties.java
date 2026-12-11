package io.github.yitingzhiqi.trustscf.reconcile;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Settings under {@code trustscf.reconcile}. Nothing secret lives here. */
@ConfigurationProperties("trustscf.reconcile")
public record ReconcileProperties(@DefaultValue Ledger ledger, @DefaultValue ScfEvents scfEvents) {

    /**
     * scf-core order events (T111).
     *
     * @param enabled consume them (tests without a broker turn it off)
     * @param env environment prefix of the topic ({@code TRUSTSCF_ENV}, default {@code dev})
     */
    public record ScfEvents(@DefaultValue("true") boolean enabled, @DefaultValue("dev") String env) {
    }

    /**
     * @param baseUrl ledger service base URL, e.g. {@code http://ledger:8080}; required
     * @param connectTimeout TCP connect timeout of one verification call
     * @param readTimeout response timeout of one verification call
     */
    public record Ledger(String baseUrl, @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("5s") Duration readTimeout) {
    }
}
