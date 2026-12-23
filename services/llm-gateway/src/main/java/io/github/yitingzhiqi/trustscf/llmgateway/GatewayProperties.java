package io.github.yitingzhiqi.trustscf.llmgateway;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("trustscf.llm-gateway")
record GatewayProperties(Duration connectTimeout, Duration readTimeout, DataSize maxRequestBody,
        DataSize maxResponseBody,
        Provider qwen, Provider deepseek, Provider openai,
        @DefaultValue("true") boolean routesEnabled, List<Route> routes,
        @DefaultValue CircuitBreakerSettings circuitBreaker, Path keyDirectory,
        @DefaultValue RerankSettings rerank) {

    static final String RESPONSES = "responses";
    static final String CHAT_COMPLETIONS = "chat-completions";

    @ConstructorBinding
    GatewayProperties {
        routes = routes == null ? List.of() : routes;
        rerank = rerank == null ? new RerankSettings(null, null) : rerank;
        if (openai != null && !RESPONSES.equals(openai.chatApi()) && !CHAT_COMPLETIONS.equals(openai.chatApi())) {
            throw new IllegalArgumentException(
                    "trustscf.llm-gateway.openai.chat-api must be responses or chat-completions");
        }
    }

    GatewayProperties(Duration connectTimeout, Duration readTimeout, DataSize maxRequestBody,
            DataSize maxResponseBody, Provider qwen, Provider deepseek, Provider openai,
            boolean routesEnabled, List<Route> routes, CircuitBreakerSettings circuitBreaker, Path keyDirectory) {
        this(connectTimeout, readTimeout, maxRequestBody, maxResponseBody, qwen, deepseek, openai,
                routesEnabled, routes, circuitBreaker, keyDirectory, null);
    }

    GatewayProperties(Duration connectTimeout, Duration readTimeout, DataSize maxRequestBody,
            DataSize maxResponseBody, Provider qwen, Provider deepseek, Provider openai,
            boolean routesEnabled, List<Route> routes, CircuitBreakerSettings circuitBreaker) {
        this(connectTimeout, readTimeout, maxRequestBody, maxResponseBody, qwen, deepseek, openai,
                routesEnabled, routes, circuitBreaker, null, null);
    }

    GatewayProperties(Duration connectTimeout, Duration readTimeout, DataSize maxRequestBody,
            DataSize maxResponseBody, Provider qwen, Provider deepseek, Provider openai) {
        this(connectTimeout, readTimeout, maxRequestBody, maxResponseBody, qwen, deepseek, openai,
                true, List.of(), new CircuitBreakerSettings(20, 10, 50, Duration.ofSeconds(30), 3));
    }

    record Provider(String baseUrl, String rerankBaseUrl, String apiKey, @DefaultValue("responses") String chatApi) {
        @ConstructorBinding
        Provider {
        }

        Provider(String baseUrl, String rerankBaseUrl, String apiKey) {
            this(baseUrl, rerankBaseUrl, apiKey, CHAT_COMPLETIONS);
        }
    }

    record Route(List<String> callers, String model, String primary, List<String> fallbacks) {
    }

    /**
     * What happens when the rerank vendor fails (ADR-0047).
     *
     * @param fallback chat model that scores the documents instead, {@code <provider>/<model>}; empty for none
     * @param primaryTimeout how long the rerank vendor may take when there is a fallback. Reranking sits on a search
     *                       whose caller gives up after 10 s, so waiting the general read timeout would be too long
     */
    record RerankSettings(String fallback, @DefaultValue("4s") Duration primaryTimeout) {
        RerankSettings {
            fallback = fallback == null || fallback.isBlank() ? null : fallback.strip();
            primaryTimeout = primaryTimeout == null ? Duration.ofSeconds(4) : primaryTimeout;
            if (primaryTimeout.isNegative() || primaryTimeout.isZero()) {
                throw new IllegalArgumentException("trustscf.llm-gateway.rerank.primary-timeout must be positive");
            }
        }
    }

    record CircuitBreakerSettings(@DefaultValue("20") int slidingWindowSize,
            @DefaultValue("10") int minimumNumberOfCalls, @DefaultValue("50") float failureRateThreshold,
            @DefaultValue("30s") Duration waitDurationInOpenState,
            @DefaultValue("3") int permittedNumberOfCallsInHalfOpenState) {
    }
}
