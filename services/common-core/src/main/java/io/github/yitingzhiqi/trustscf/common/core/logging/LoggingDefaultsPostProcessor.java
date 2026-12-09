package io.github.yitingzhiqi.trustscf.common.core.logging;

import io.github.yitingzhiqi.trustscf.common.core.DefaultPropertiesPostProcessor;

/**
 * Structured JSON console logs (ECS) with masking, for every service and every profile.
 * Masking runs inside the structured writer, so there is deliberately no plain-text mode:
 * a human-readable console would bypass it. Pipe the output through {@code jq} to read it.
 */
public class LoggingDefaultsPostProcessor extends DefaultPropertiesPostProcessor {

    public LoggingDefaultsPostProcessor() {
        super("trustscfCommonLoggingDefaults", "/META-INF/trustscf/logging-defaults.properties");
    }
}
