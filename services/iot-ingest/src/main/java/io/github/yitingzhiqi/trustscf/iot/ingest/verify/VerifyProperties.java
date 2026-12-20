package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code trustscf.iot.verify.*}: where window verification reads originals and asks the chain (T602). Optional
 * like the window query: without them iot-ingest still ingests and the verification answers 503.
 *
 * @param ledgerUrl ledger service base address, e.g. {@code http://ledger:8080}
 * @param s3Endpoint SeaweedFS S3 gateway, e.g. {@code http://seaweedfs:8333} (same S3_* variables as flink-jobs)
 * @param bucket    bucket flink-jobs writes batch files to
 * @param accessKey S3 key; give iot-ingest one that may only read this bucket
 * @param secretKey its secret, from the environment only
 */
@ConfigurationProperties("trustscf.iot.verify")
public record VerifyProperties(String ledgerUrl, String s3Endpoint, @DefaultValue("us-east-1") String s3Region,
        @DefaultValue("trustscf-iot") String bucket, String accessKey, String secretKey,
        @DefaultValue("2s") Duration connectTimeout, @DefaultValue("10s") Duration readTimeout) {

    boolean ledgerConfigured() {
        return ledgerUrl != null && !ledgerUrl.isBlank();
    }

    boolean storeConfigured() {
        return s3Endpoint != null && !s3Endpoint.isBlank() && accessKey != null && !accessKey.isBlank()
                && secretKey != null && !secretKey.isBlank();
    }

    @Override
    public String toString() {
        // Never print the S3 secret (AGENTS.md section 7).
        return "VerifyProperties[ledgerUrl=" + ledgerUrl + ", s3Endpoint=" + s3Endpoint + ", bucket=" + bucket + "]";
    }
}
