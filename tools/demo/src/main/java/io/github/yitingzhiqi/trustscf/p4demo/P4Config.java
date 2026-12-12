package io.github.yitingzhiqi.trustscf.p4demo;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

record P4Config(URI gateway, String qwenKey, boolean openAi, Path work) {

    static P4Config parse(String[] args, Map<String, String> env) {
        if (args.length != 1 || args[0].isBlank()) {
            throw new IllegalArgumentException("expected the temporary work directory");
        }
        String url = env.getOrDefault("TRUSTSCF_AI_GATEWAY_URL", "");
        URI gateway;
        try {
            gateway = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid gateway root URL");
        }
        if (!"http".equals(gateway.getScheme()) || !"127.0.0.1".equals(gateway.getHost())
                || gateway.getPort() <= 0 || gateway.getPort() > 65535 || gateway.getUserInfo() != null
                || !gateway.getPath().isEmpty() || gateway.getQuery() != null || gateway.getFragment() != null) {
            throw new IllegalArgumentException("expected a loopback HTTP gateway root URL with an explicit port");
        }
        if (!"true".equals(env.get("TRUSTSCF_AI_GATEWAY_ENABLED"))
                || !"demo-modelclient".equals(env.get("TRUSTSCF_AI_GATEWAY_CALLER_ID"))) {
            throw new IllegalArgumentException("ModelClient gateway mode and demo-modelclient caller are required");
        }
        String key = env.getOrDefault("TRUSTSCF_DASHSCOPE_API_KEY", "");
        if (key.isBlank()) {
            throw new IllegalArgumentException("TRUSTSCF_DASHSCOPE_API_KEY is required");
        }
        return new P4Config(gateway, key, !env.getOrDefault("TRUSTSCF_OPENAI_API_KEY", "").isBlank(),
                Path.of(args[0]));
    }
}
