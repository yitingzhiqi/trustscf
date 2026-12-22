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
        @DefaultValue CircuitBreakerSettings circuitBreaker, Path keyDirectory) {

    static final String RESPONSES = "responses";
    static final String CHAT_COMPLETIONS = "chat-completions";

    @ConstructorBinding
    GatewayProperties {
        routes = routes == null ? List.of() : routes;
        if (openai != null && !RESPONSES.equals(openai.chatApi()) && !CHAT_COMPLETIONS.equals(openai.chatApi())) {
            throw new IllegalArgumentException(
                    "trustscf.llm-gateway.openai.chat-api must be responses or chat-completions");
        }
    }

    GatewayProperties(Duration connectTimeout, Duration readTimeout, DataSize maxRequestBody,
            DataSize maxResponseBody, Provider qwen, Provider deepseek, Provider openai,
            boolean routesEnabled, List<Route> routes, CircuitBreakerSettings circuitBreaker) {
        this(connectTimeout, readTimeout, maxRequestBody, maxResponseBody, qwen, deepseek, openai,
                routesEnabled, routes, circuitBreaker, null);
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

    record CircuitBreakerSettings(@DefaultValue("20") int slidingWindowSize,
            @DefaultValue("10") int minimumNumberOfCalls, @DefaultValue("50") float failureRateThreshold,
            @DefaultValue("30s") Duration waitDurationInOpenState,
            @DefaultValue("3") int permittedNumberOfCallsInHalfOpenState) {
    }
}
