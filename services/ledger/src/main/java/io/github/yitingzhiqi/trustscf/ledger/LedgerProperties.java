package io.github.yitingzhiqi.trustscf.ledger;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings under {@code trustscf.ledger}. Connection details (chain config file, contract address)
 * come from the environment; nothing secret is set here.
 */
@ConfigurationProperties("trustscf.ledger")
public record LedgerProperties(@DefaultValue Chain chain, @DefaultValue Dispatch dispatch) {

    public enum ChainMode {
        /** FISCO BCOS through the TrustLedger contract (ADR-0002). */
        FISCO,
        /** In-memory reference implementation; for {@code make dev-run} and tests only, loses data on restart. */
        IN_MEMORY
    }

    /**
     * @param mode which chain adapter to use; deliberately has no default so a deployment cannot
     *     silently fall back to the in-memory ledger
     */
    public record Chain(ChainMode mode, @DefaultValue Fisco fisco) {
    }

    /**
     * @param configFile path of the SDK {@code config.toml}; node certificates and the account key
     *     sit next to it and are never committed
     * @param group chain group id
     * @param contractAddress address of the deployed TrustLedger contract
     */
    public record Fisco(String configFile, @DefaultValue("group0") String group, String contractAddress) {
    }

    /**
     * @param enabled run the background dispatcher (off in tests that drive it by hand)
     * @param dispatchOnAccept try the chain right after accepting a write, so the caller gets the
     *     receipt at once when the chain is up
     * @param pollInterval delay between two scans of due messages
     * @param batchSize messages handled per scan
     * @param lease how long a claimed message stays invisible to other workers; must exceed the
     *     chain call timeout so that two workers never send the same message at the same time
     * @param maxAttempts attempts before a message goes to the dead letter state
     * @param initialBackoff delay after the first failed attempt; doubles each time
     * @param maxBackoff upper bound of the delay
     */
    public record Dispatch(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("true") boolean dispatchOnAccept,
            @DefaultValue("2s") Duration pollInterval,
            @DefaultValue("50") int batchSize,
            @DefaultValue("60s") Duration lease,
            @DefaultValue("10") int maxAttempts,
            @DefaultValue("2s") Duration initialBackoff,
            @DefaultValue("10m") Duration maxBackoff) {

        public Dispatch {
            if (batchSize < 1 || maxAttempts < 1) {
                throw new IllegalArgumentException("batch-size and max-attempts must be at least 1");
            }
            if (initialBackoff.isNegative() || initialBackoff.isZero() || maxBackoff.compareTo(initialBackoff) < 0) {
                throw new IllegalArgumentException("Need 0 < initial-backoff <= max-backoff");
            }
        }
    }
}
