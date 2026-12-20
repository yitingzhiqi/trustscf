package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

import io.github.yitingzhiqi.trustscf.iot.ingest.IotIngestProperties;
import io.github.yitingzhiqi.trustscf.iot.ingest.query.BatchWindowRepository;
import java.net.URI;
import java.net.http.HttpClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

@Configuration(proxyBeanMethods = false)
class VerifyConfiguration {

    @Bean
    WindowVerifier windowVerifier(IotIngestProperties iot, BatchWindowRepository windows, OriginalStore originalStore,
            LedgerVerifier ledgerVerifier) {
        return new WindowVerifier(iot.env(), windows, originalStore, ledgerVerifier);
    }

    /** Closed with the context (S3OriginalStore closes its S3 client). */
    @Bean
    OriginalStore originalStore(VerifyProperties properties) {
        if (!properties.storeConfigured()) {
            // Ingestion does not need object storage; only this check does, and it says so per request (503).
            return key -> {
                throw new IllegalStateException("trustscf.iot.verify.s3-endpoint, access-key and secret-key"
                        + " (S3_ENDPOINT, S3_ACCESS_KEY, S3_SECRET_KEY) are not set");
            };
        }
        S3Client s3 = S3Client.builder()
                .endpointOverride(URI.create(properties.s3Endpoint()))
                .region(Region.of(properties.s3Region()))
                // SeaweedFS serves buckets as paths, not as subdomains.
                .forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.accessKey(), properties.secretKey())))
                .httpClient(UrlConnectionHttpClient.builder()
                        .connectionTimeout(properties.connectTimeout())
                        .socketTimeout(properties.readTimeout())
                        .build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .build();
        return new S3OriginalStore(s3, properties.bucket());
    }

    @Bean
    LedgerVerifier ledgerVerifier(VerifyProperties properties) {
        if (!properties.ledgerConfigured()) {
            return (key, hash) -> {
                throw new IllegalStateException("trustscf.iot.verify.ledger-url (TRUSTSCF_IOT_VERIFY_LEDGER_URL)"
                        + " is not set");
            };
        }
        var requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(properties.connectTimeout()).build());
        requestFactory.setReadTimeout(properties.readTimeout());
        return new HttpLedgerVerifier(RestClient.builder().baseUrl(properties.ledgerUrl())
                .requestFactory(requestFactory).build());
    }
}
