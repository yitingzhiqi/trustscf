package io.github.yitingzhiqi.trustscf.common.idempotency;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Registers {@link IdempotencyInterceptor} in servlet services. A separate auto-configuration
 * ordered after {@link IdempotencyAutoConfiguration}, because {@code @ConditionalOnBean} only
 * sees beans that are already registered.
 */
@AutoConfiguration(after = IdempotencyAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(WebMvcConfigurer.class)
@ConditionalOnBean(IdempotencyGuard.class)
public class IdempotencyWebAutoConfiguration {

    @Bean
    IdempotencyInterceptor idempotencyInterceptor(IdempotencyGuard guard) {
        return new IdempotencyInterceptor(guard);
    }

    @Bean
    WebMvcConfigurer idempotencyWebMvcConfigurer(IdempotencyInterceptor interceptor) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(interceptor);
            }
        };
    }
}
