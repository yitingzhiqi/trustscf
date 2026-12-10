package io.github.yitingzhiqi.trustscf.knowledge.storage;

import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeProperties;
import java.net.URI;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

@Configuration(proxyBeanMethods = false)
class StorageConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    S3Client knowledgeS3Client(KnowledgeProperties properties) {
        KnowledgeProperties.Storage storage = properties.storage();
        require(storage.endpoint(), "trustscf.knowledge.storage.endpoint (S3_ENDPOINT), e.g. http://seaweedfs:8333");
        require(storage.accessKey(), "trustscf.knowledge.storage.access-key (S3_ACCESS_KEY)");
        require(storage.secretKey(), "trustscf.knowledge.storage.secret-key (S3_SECRET_KEY)");
        return S3Client.builder()
                .endpointOverride(URI.create(storage.endpoint()))
                .region(Region.of(storage.region()))
                // SeaweedFS serves buckets as paths, not as subdomains.
                .forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(storage.accessKey(), storage.secretKey())))
                .httpClient(UrlConnectionHttpClient.create())
                // Newer SDKs add CRC trailers to every upload by default; S3-compatible stores do not all accept
                // them. Only send or check checksums where the operation requires one.
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    ObjectStore objectStore(S3Client knowledgeS3Client, KnowledgeProperties properties) {
        return new S3ObjectStore(knowledgeS3Client, properties.storage().bucket());
    }

    private static void require(String value, String what) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(what + " is required");
        }
    }
}
