package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("trustscf.llm-gateway")
record GatewayProperties(Duration connectTimeout, Duration readTimeout, DataSize maxRequestBody,
        DataSize maxResponseBody,
        Provider qwen, Provider deepseek, Provider openai) {

    record Provider(String baseUrl, String rerankBaseUrl, String apiKey) {
    }
}
