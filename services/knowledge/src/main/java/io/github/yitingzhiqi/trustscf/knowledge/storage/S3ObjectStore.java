package io.github.yitingzhiqi.trustscf.knowledge.storage;

import java.util.Objects;
import java.util.Optional;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * {@link ObjectStore} over the plain S3 API (SeaweedFS in every environment, docs/environments.md). The
 * bucket is created on the first write that finds it missing, so a fresh environment needs no setup step.
 */
public class S3ObjectStore implements ObjectStore {

    private final S3Client s3;
    private final String bucket;
    private volatile boolean bucketKnown;

    public S3ObjectStore(S3Client s3, String bucket) {
        this.s3 = Objects.requireNonNull(s3, "s3");
        this.bucket = Objects.requireNonNull(bucket, "bucket");
    }

    @Override
    public void put(String key, byte[] content, String contentType) {
        try {
            ensureBucket();
            s3.putObject(b -> b.bucket(bucket).key(key).contentType(contentType).contentLength((long) content.length),
                    RequestBody.fromBytes(content));
        } catch (SdkException e) {
            throw new StorageUnavailableException("S3 put failed: " + e.getClass().getSimpleName(), e);
        }
    }

    @Override
    public Optional<byte[]> get(String key) {
        try {
            return Optional.of(s3.getObjectAsBytes(b -> b.bucket(bucket).key(key)).asByteArray());
        } catch (NoSuchKeyException | NoSuchBucketException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw new StorageUnavailableException("S3 get failed with HTTP " + e.statusCode(), e);
        } catch (SdkException e) {
            throw new StorageUnavailableException("S3 get failed: " + e.getClass().getSimpleName(), e);
        }
    }

    private void ensureBucket() {
        if (bucketKnown) {
            return;
        }
        try {
            s3.headBucket(b -> b.bucket(bucket));
        } catch (NoSuchBucketException e) {
            createBucket();
        } catch (S3Exception e) {
            if (e.statusCode() != 404) {
                throw e;
            }
            createBucket();
        }
        bucketKnown = true;
    }

    private void createBucket() {
        try {
            s3.createBucket(b -> b.bucket(bucket));
        } catch (BucketAlreadyOwnedByYouException e) {
            // Another instance created it first.
        }
    }
}
