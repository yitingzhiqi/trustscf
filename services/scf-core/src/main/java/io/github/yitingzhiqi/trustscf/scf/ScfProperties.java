package io.github.yitingzhiqi.trustscf.scf;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Settings under {@code trustscf.scf}. Nothing secret lives here. */
@ConfigurationProperties("trustscf.scf")
public record ScfProperties(@DefaultValue Ledger ledger, @DefaultValue Outbox outbox,
        @DefaultValue Financing financing, @DefaultValue Events events) {

    /**
     * Business events to Kafka (T111). The broker address is Spring's {@code spring.kafka.bootstrap-servers}.
     *
     * @param enabled run the background publisher (tests that drive it by hand turn it off)
     * @param env environment prefix of the topic names ({@code TRUSTSCF_ENV}, default {@code dev})
     * @param pollInterval delay between two scans for due rows
     * @param batchSize rows handled per scan
     * @param lease how long a claimed row stays invisible to other workers; longer than {@code sendTimeout}
     * @param sendTimeout how long one send waits for the broker's acknowledgement
     * @param initialBackoff delay after the first failed send; doubles each time
     * @param maxBackoff upper bound of the delay; rows are retried until the broker takes them
     */
    public record Events(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("dev") String env,
            @DefaultValue("1s") Duration pollInterval,
            @DefaultValue("50") int batchSize,
            @DefaultValue("60s") Duration lease,
            @DefaultValue("15s") Duration sendTimeout,
            @DefaultValue("2s") Duration initialBackoff,
            @DefaultValue("5m") Duration maxBackoff) {

        public Events {
            if (batchSize < 1) {
                throw new IllegalArgumentException("trustscf.scf.events.batch-size must be at least 1");
            }
            if (sendTimeout.compareTo(lease) >= 0) {
                throw new IllegalArgumentException("trustscf.scf.events.send-timeout must be shorter than the lease");
            }
            if (!initialBackoff.isPositive() || maxBackoff.compareTo(initialBackoff) < 0) {
                throw new IllegalArgumentException("Need 0 < initial-backoff <= max-backoff");
            }
        }
    }

    public record Financing(@DefaultValue("5m") Duration confirmationTtl) {

        public Financing {
            if (confirmationTtl.compareTo(Duration.ofMillis(1)) < 0) {
                throw new IllegalArgumentException("trustscf.scf.financing.confirmation-ttl must be at least 1 ms");
            }
        }
    }

    /**
     * @param baseUrl ledger service base URL, e.g. {@code http://ledger:8080}; required
     * @param connectTimeout TCP connect timeout of one call
     * @param readTimeout response timeout of one call; must stay below {@link Outbox#lease()}
     */
    public record Ledger(String baseUrl, @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("10s") Duration readTimeout) {
    }

    /**
     * @param enabled run the background dispatcher (tests that drive it by hand turn it off)
     * @param pollInterval delay between two scans for due rows
     * @param batchSize rows handled per scan
     * @param lease how long a claimed row stays invisible to other workers; longer than a ledger call
     * @param initialBackoff delay after the first failed delivery; doubles each time
     * @param maxBackoff upper bound of the delay. Rows are retried until the ledger takes them: from
     *     scf-core's side every transport failure is temporary, and a rejection is final at once
     */
    public record Outbox(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("1s") Duration pollInterval,
            @DefaultValue("50") int batchSize,
            @DefaultValue("60s") Duration lease,
            @DefaultValue("2s") Duration initialBackoff,
            @DefaultValue("5m") Duration maxBackoff) {

        public Outbox {
            if (batchSize < 1) {
                throw new IllegalArgumentException("trustscf.scf.outbox.batch-size must be at least 1");
            }
            if (!initialBackoff.isPositive() || maxBackoff.compareTo(initialBackoff) < 0) {
                throw new IllegalArgumentException("Need 0 < initial-backoff <= max-backoff");
            }
        }
    }
}
