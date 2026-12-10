package io.github.yitingzhiqi.trustscf.knowledge;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * Settings under {@code trustscf.knowledge}. The only secret, the S3 secret key, comes from the environment
 * ({@code S3_SECRET_KEY}) and is never printed: {@link Storage#toString()} leaves it out.
 *
 * @param maxDocumentSize largest accepted original; larger imports answer 413
 */
@ConfigurationProperties("trustscf.knowledge")
public record KnowledgeProperties(@DefaultValue("1MB") DataSize maxDocumentSize, @DefaultValue Ledger ledger,
        @DefaultValue Storage storage, @DefaultValue Anchoring anchoring) {

    /**
     * @param baseUrl ledger service base URL, e.g. {@code http://ledger:8080}; required
     * @param connectTimeout TCP connect timeout of one ledger call
     * @param readTimeout response timeout of one ledger call; must be shorter than the anchoring lease
     */
    public record Ledger(String baseUrl, @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("5s") Duration readTimeout) {
    }

    /**
     * Plain S3 API (SeaweedFS). Endpoint, access key and secret key are required.
     *
     * @param bucket created on first use when missing
     */
    public record Storage(String endpoint, @DefaultValue("us-east-1") String region,
            @DefaultValue("trustscf-knowledge") String bucket, String accessKey, String secretKey) {

        @Override
        public String toString() {
            return "Storage[endpoint=" + endpoint + ", region=" + region + ", bucket=" + bucket + ", accessKey="
                    + accessKey + ", secretKey=" + (secretKey == null || secretKey.isEmpty() ? "<unset>" : "<set>")
                    + "]";
        }
    }

    /**
     * Handing PENDING versions to the ledger (ADR-0015).
     *
     * @param enabled run the background dispatcher; imports still try once inline when false
     * @param pollInterval delay between dispatcher runs
     * @param batchSize versions handed over per run
     * @param lease how long one dispatcher owns a version it is sending
     * @param initialBackoff wait after the first failed attempt; doubles per attempt
     * @param maxBackoff upper bound of the wait between attempts
     */
    public record Anchoring(@DefaultValue("true") boolean enabled, @DefaultValue("2s") Duration pollInterval,
            @DefaultValue("20") int batchSize, @DefaultValue("30s") Duration lease,
            @DefaultValue("2s") Duration initialBackoff, @DefaultValue("5m") Duration maxBackoff) {
    }
}
