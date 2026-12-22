package io.github.yitingzhiqi.trustscf.common.ai;

import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Wires a {@link ModelClient}. Keys come from {@code trustscf.ai.<provider>.api-key} or, if that is
 * empty, from the {@code TRUSTSCF_DASHSCOPE_API_KEY} / {@code TRUSTSCF_ANTHROPIC_API_KEY} /
 * {@code TRUSTSCF_OPENAI_API_KEY} / {@code TRUSTSCF_DEEPSEEK_API_KEY}
 * environment variables. A missing key does not stop the service from starting: that provider's
 * calls fail with {@code NOT_CONFIGURED}, so a service that never calls a model needs no key.
 *
 * <p>Spring AI's own starters are not used, so their auto-configurations (compiled against Boot
 * 4.1, ADR-001 R7) never run and never read {@code spring.ai.*} or vendor environment variables.
 */
@AutoConfiguration
@EnableConfigurationProperties(ModelClientProperties.class)
public class ModelClientAutoConfiguration {

    static final String QWEN_KEY_ENV = "TRUSTSCF_DASHSCOPE_API_KEY";
    static final String CLAUDE_KEY_ENV = "TRUSTSCF_ANTHROPIC_API_KEY";
    static final String OPENAI_KEY_ENV = "TRUSTSCF_OPENAI_API_KEY";
    static final String DEEPSEEK_KEY_ENV = "TRUSTSCF_DEEPSEEK_API_KEY";

    private static final Logger log = LoggerFactory.getLogger(ModelClientAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    ModelClient modelClient(ModelClientProperties props, Environment env,
            ObjectProvider<ObservationRegistry> observationRegistry) {
        ObservationRegistry observations = observationRegistry.getIfAvailable(() -> ObservationRegistry.NOOP);
        ModelClientProperties.Gateway gateway = props.getGateway();
        if (gateway.isEnabled()) {
            String baseUrl = firstText(gateway.getBaseUrl(), env.getProperty("TRUSTSCF_AI_GATEWAY_URL"));
            String callerOverride = firstText(gateway.getCallerId(), env.getProperty("TRUSTSCF_AI_GATEWAY_CALLER_ID"));
            String callerId = firstText(callerOverride, env.getProperty("spring.application.name"));
            log.warn("Claude is unavailable in ModelClient gateway mode");
            return ModelClients.createViaGateway(props, baseUrl, callerId, observations);
        }
        String qwenKey = firstText(props.getQwen().getApiKey(), env.getProperty(QWEN_KEY_ENV));
        String claudeKey = firstText(props.getClaude().getApiKey(), env.getProperty(CLAUDE_KEY_ENV));
        String openAiKey = firstText(props.getOpenai().getApiKey(), env.getProperty(OPENAI_KEY_ENV));
        String deepSeekKey = firstText(props.getDeepseek().getApiKey(), env.getProperty(DEEPSEEK_KEY_ENV));
        DefaultModelClient client = ModelClients.create(props, qwenKey, claudeKey, openAiKey, deepSeekKey,
                observations);
        log.info("ModelClient wired: chat providers={} default={} embeddings={}",
                client.configuredChatProviders(), props.getDefaultChatProvider(),
                ModelClients.hasText(qwenKey) ? "QWEN" : "none");
        return client;
    }

    private static String firstText(String a, String b) {
        return ModelClients.hasText(a) ? a : b;
    }
}
