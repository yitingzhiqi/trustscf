package io.github.yitingzhiqi.trustscf.common.tracing;

import io.github.yitingzhiqi.trustscf.common.core.DefaultPropertiesPostProcessor;

/** Sampling and propagation conventions shared by every traced service. */
public class TracingDefaultsPostProcessor extends DefaultPropertiesPostProcessor {

    public TracingDefaultsPostProcessor() {
        super("trustscfCommonTracingDefaults", "/META-INF/trustscf/tracing-defaults.properties");
    }
}
