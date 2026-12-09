package io.github.yitingzhiqi.trustscf.common.idempotency;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a controller method as an idempotent external entry point. The client must send an
 * {@code Idempotency-Key} header; {@link IdempotencyInterceptor} lets only the first request
 * per (scope, key) through. Put {@link IdempotencyRecordRepository#claim} in the method's
 * transaction as well, so a lost Redis key cannot cause a second write.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Idempotent {

    /** Namespace of the key, unique per operation, e.g. {@code scf.financing-apply}. */
    String scope();

    /** How long a request may hold the key before a retry may take over. */
    long processingTtlSeconds() default 30;

    /** How long a completed key rejects duplicates (the client's retry window). */
    long doneTtlSeconds() default 86_400;
}
