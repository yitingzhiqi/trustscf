package io.github.yitingzhiqi.trustscf.llmgateway;

import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;

@ConfigurationProperties("trustscf.llm-gateway.rate-limit")
record RateLimitSettings(@DefaultValue("true") boolean enabled,
        @DefaultValue("trustscf:llm-gateway") String keyPrefix,
        @DefaultValue Limits defaults, Map<String, Limits> callers) {

    private static final String PATH = "trustscf.llm-gateway.rate-limit.";
    private static final Pattern CALLER_PROPERTY = Pattern.compile(Pattern.quote(PATH + "callers")
            + "(?:\\.(.+)|\\[(.+)\\])\\.[^.]+");

    RateLimitSettings {
        callers = callers == null ? Map.of() : Map.copyOf(callers);
        validatePositive(PATH + "defaults.requests-per-minute", defaults.requestsPerMinute());
        validatePositive(PATH + "defaults.tokens-per-day", defaults.tokensPerDay());
        callers.forEach((caller, limits) -> {
            String path = PATH + "callers[" + caller + "]";
            validateCaller(caller);
            if (limits.requestsPerMinute() != null) {
                validatePositive(path + ".requests-per-minute", limits.requestsPerMinute());
            }
            if (limits.tokensPerDay() != null) {
                validatePositive(path + ".tokens-per-day", limits.tokensPerDay());
            }
        });
    }

    static RateLimitSettings disabled() {
        return new RateLimitSettings(false, "trustscf:llm-gateway", new Limits(60, 2_000_000), Map.of());
    }

    Limits forCaller(String caller) {
        Limits override = callers.get(caller);
        if (override == null) {
            return defaults;
        }
        return new Limits(override.requestsPerMinute() == null ? defaults.requestsPerMinute()
                : override.requestsPerMinute(), override.tokensPerDay() == null ? defaults.tokensPerDay()
                : override.tokensPerDay());
    }

    static void validateCallerProperties(ConfigurableEnvironment environment) {
        // Relaxed binding can drop characters from unbracketed names before binding the map.
        for (var source : environment.getPropertySources()) {
            if (source instanceof EnumerablePropertySource<?> properties) {
                for (String name : properties.getPropertyNames()) {
                    var match = CALLER_PROPERTY.matcher(name);
                    if (match.matches()) {
                        validateCaller(match.group(1) == null ? match.group(2) : match.group(1));
                    }
                }
            }
        }
    }

    private static void validateCaller(String caller) {
        if (!ChatRoutes.CALLER_ID.matcher(caller).matches()) {
            throw new IllegalArgumentException(PATH + "callers[" + caller + "] is not a valid caller ID");
        }
    }

    private static void validatePositive(String path, Integer limit) {
        if (limit == null || limit <= 0) {
            throw new IllegalArgumentException(path + " must be a positive integer");
        }
    }

    record Limits(Integer requestsPerMinute, Integer tokensPerDay) {
    }
}
