package io.github.yitingzhiqi.trustscf.common.core.logging;

import io.github.yitingzhiqi.trustscf.common.core.DefaultPropertiesPostProcessor;
import java.util.function.Predicate;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Structured JSON console logs (ECS) with masking, for every service. With the {@code local}
 * profile the console stays human-readable for debugging.
 */
public class LoggingDefaultsPostProcessor extends DefaultPropertiesPostProcessor {

    static final String LOCAL_PROFILE = "local";

    public LoggingDefaultsPostProcessor() {
        super("trustscfCommonLoggingDefaults", "/META-INF/trustscf/logging-defaults.properties");
    }

    @Override
    protected Predicate<String> skip(ConfigurableEnvironment environment) {
        boolean local = environment.matchesProfiles(LOCAL_PROFILE);
        return key -> local && key.equals("logging.structured.format.console");
    }
}
